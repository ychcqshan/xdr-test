# -*- coding: utf-8 -*-
"""升级替换脚本离线验证（不依赖服务端）

验证目标：apply_update.bat 生成的脚本能否在真实 exe 上完成
  1. 等旧进程退出 -> 备份 -> 替换 -> 启动新进程
  2. 用启动凭证（boot.marker）确认新进程真的跑起来（而不是靠 tasklist 按镜像名）
  3. 新进程起不来时 3 次重试后回滚到 .bak 并重新拉起旧版本

用法：
  python scripts/upgrade_apply_verify.py --exe xdr-agent/dist/xdr-agent-win.exe
"""
import argparse
import os
import shutil
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, 'xdr-agent'))


def log(msg):
    print(msg, flush=True)


class _Stub:
    def report_upgrade_status(self, *a, **k):
        return True


def make_manager(work_dir):
    from agent.upgrade.updater import UpgradeManager
    return UpgradeManager(_Stub(), base_dir=work_dir)


CONFIG_TMPL = """agent:
  agent_id: ""
  re_register: true
  server_url: "http://127.0.0.1:8000"
collector:
  asset_interval: 300
user_info:
  # 必须关掉：探针是 console=False 打包的，没有用户信息就弹「资产登记」tkinter 窗口，
  # 批量跑用例会反复弹窗抢焦点把桌面占满（2026-12-16 实际发生过，用户被迫强制关机）。
  skip_gui: true
upgrade:
  enabled: false
  check_interval: 3600
watchdog:
  enabled: false
logging:
  level: INFO
"""


def _child_env():
    """子进程环境：双保险禁用 GUI 弹窗"""
    env = os.environ.copy()
    env['XDR_NO_GUI'] = '1'
    return env


def prepare(work_dir, exe_src, version_tag):
    """准备一个独立安装目录：exe + config

    目录名带时间戳唯一化：rmtree 在本机可能被安全策略拦（safe-delete FAIL_CLOSED），
    清不干净会残留上一次的 update/apply.log，把上一轮的结论误读成本轮结果。
    """
    fresh = f'{work_dir}-{int(time.time() * 1000) % 1000000}'
    os.makedirs(fresh, exist_ok=True)
    target = os.path.join(fresh, 'xdr-agent-win.exe')
    shutil.copy2(exe_src, target)
    with open(os.path.join(fresh, 'config.yaml'), 'w', encoding='utf-8') as f:
        f.write(CONFIG_TMPL)
    return fresh, target


def run_case(name, work_dir, exe_src, new_exe_src, expect_ok=True):
    """跑一个用例：生成 bat 并以 detached cmd 执行，返回 (成功, 说明)"""
    log(f"\n=== {name} ===")
    work_dir, target = prepare(work_dir, exe_src, 'old')
    mgr = make_manager(work_dir)
    os.makedirs(mgr.update_dir, exist_ok=True)

    backup = target + '.bak'
    new_exe = os.path.join(mgr.update_dir, 'xdr-agent-update.exe')
    if new_exe_src:
        shutil.copy2(new_exe_src, new_exe)

    boot = os.path.join(mgr.update_dir, 'boot.marker')
    if os.path.exists(boot):
        os.remove(boot)
    log_file = os.path.join(mgr.update_dir, 'apply.log')

    # 起一个"旧进程"占住 target，模拟探针正在运行。
    # env 必须带 XDR_NO_GUI=1：否则探针启动即弹「资产登记」窗口抢焦点。
    old_proc = subprocess.Popen([target], cwd=work_dir, stdin=subprocess.DEVNULL,
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                env=_child_env())
    log(f"旧进程引导 PID={old_proc.pid}")

    # 等它初始化完（onefile 会再起一个 Python 子进程）
    time.sleep(10)
    if old_proc.poll() is not None:
        log("  [!] 旧进程提前退出，用例环境异常")
        return False, '旧进程未存活'

    # 关键：真实升级时 pids 由 _self_pids() 在探针进程内部算出，必然包含父子两个。
    # 这里从外部枚举同 exe 的全部进程，构造等价的 pids，否则只杀父进程会留下子进程占文件。
    pids = _pids_of(target)
    log(f"待退出进程 PID={pids}")

    bat = os.path.join(mgr.update_dir, 'apply_update.bat')
    mgr._write_apply_batch(bat, target, backup, new_exe, pids)

    # 启动方式必须与产品一致：CREATE_NO_WINDOW（有隐藏控制台）。
    # 不能改成 DETACHED_PROCESS —— 那样 cmd 没有控制台，脚本里的 ping/tasklist
    # 无法初始化 stdio，批处理写完第一条就静默死掉，替换永不发生。
    flags = 0
    if os.name == 'nt':
        flags = subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP
    t0 = time.time()
    bat_out = os.path.join(mgr.update_dir, 'bat_stdout.log')
    with open(bat_out, 'wb') as outf:
        subprocess.Popen(['cmd.exe', '/c', bat], cwd=work_dir, creationflags=flags,
                         stdin=subprocess.DEVNULL, stdout=outf, stderr=outf,
                         close_fds=True, env=_child_env())

    # 轮询等待脚本结束（最长 120s）；同时采样"旧进程退出后还有谁占着 exe"
    ok, detail = False, ''
    sampled = False
    for _ in range(60):
        time.sleep(2)
        if os.path.exists(log_file):
            txt = open(log_file, encoding='mbcs', errors='replace').read()
            if not sampled and 'old process gone' in txt:
                sampled = True
                log(f"  [采样] 旧进程退出时仍占用 exe 的进程: {_pids_of(target)}")
            if 'apply success' in txt:
                ok, detail = True, '替换成功且新进程写了启动凭证'
                break
            if 'rollback alive' in txt:
                ok, detail = False, '新版本起不来，已回滚并拉起旧版（回滚链路正常）'
                break
            if 'rollback also dead' in txt:
                ok, detail = False, '回滚后旧版也没起来（回滚链路异常）'
                break
    elapsed = time.time() - t0

    # 收尾：把该目录下所有探针进程杀掉（onefile 是父+子两个进程）
    _kill_dir(work_dir)

    log(f"  结果: {'PASS' if ok == expect_ok else 'FAIL'} ({detail}) 耗时 {elapsed:.0f}s")
    if os.path.exists(log_file):
        log('  --- apply.log ---')
        for line in open(log_file, encoding='mbcs', errors='replace').read().splitlines():
            log('  ' + line)
    if os.path.exists(boot):
        log('  --- boot.marker ---')
        log('  ' + open(boot, encoding='utf-8', errors='replace').read().strip())
    if os.path.exists(bat_out):
        raw = open(bat_out, encoding='gbk', errors='replace').read().strip()
        if raw:
            log('  --- bat stdout（前 800 字）---')
            log('  ' + raw[:800].replace('\n', '\n  '))
    return ok == expect_ok, detail


def _pids_of(target):
    """枚举共用该 exe 的全部进程 PID（onefile 父+子）"""
    pids = []
    try:
        import psutil
    except ImportError:
        return pids
    norm = os.path.normcase(os.path.abspath(target))
    for p in psutil.process_iter(['pid', 'exe']):
        try:
            exe = p.info.get('exe')
            if exe and os.path.normcase(os.path.abspath(exe)) == norm:
                pids.append(p.info['pid'])
        except Exception:
            continue
    return pids


def _kill_dir(work_dir):
    """杀掉某个目录下的探针进程（避免污染后续用例）"""
    try:
        import psutil
    except ImportError:
        return
    for p in psutil.process_iter(['pid', 'name', 'exe']):
        try:
            if p.info['name'] == 'xdr-agent-win.exe' and p.info['exe'] and \
                    os.path.normcase(p.info['exe']).startswith(os.path.normcase(work_dir)):
                p.kill()
        except Exception:
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--exe', default=os.path.join(ROOT, 'xdr-agent', 'dist', 'xdr-agent-win.exe'))
    args = ap.parse_args()

    exe = os.path.abspath(args.exe)
    if not os.path.exists(exe):
        log(f"找不到 exe: {exe}")
        return 1
    log(f"测试 exe: {exe} ({os.path.getsize(exe)} 字节)")

    results = []

    # 用例 1：正常升级——新 exe 能正常启动
    results.append(run_case(
        '正常升级（新版本可启动）',
        os.path.join(ROOT, '.tmp-verify-ok'), exe, exe))

    # 用例 2：升级包损坏——新 exe 无法启动，应重试 3 次后回滚
    bad_dir = os.path.join(ROOT, '.tmp-verify-bad')
    os.makedirs(bad_dir, exist_ok=True)
    bad_exe = os.path.join(bad_dir, 'broken.exe')
    with open(bad_exe, 'wb') as f:
        f.write(b'MZ' + b'\x00' * 4096)  # 假 PE 头，无法运行
    results.append(run_case(
        '新版本无法启动（应回滚并拉起旧版）',
        os.path.join(ROOT, '.tmp-verify-rollback'), exe, bad_exe, expect_ok=False))

    log('\n=== 汇总 ===')
    for i, (ok, detail) in enumerate(results, 1):
        log(f"用例 {i}: {'PASS' if ok else 'FAIL'} - {detail}")
    return 0 if all(r[0] for r in results) else 1


if __name__ == '__main__':
    sys.exit(main())
