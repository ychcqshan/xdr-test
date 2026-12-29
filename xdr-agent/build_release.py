# -*- coding: utf-8 -*-
"""
生成 Windows 探针分发包 xdr-agent-win.zip

为什么不再单独分发 exe：
    只给 exe 的话，终端使用者还要自己找 config.yaml、自己想办法开机自启，
    部署动作无法标准化。打成 zip 把「程序 + 配置 + 自启脚本 + 说明」一次给全，
    双击 install-service.bat 就能完成安装。

编码约定（踩过的坑）：
    .bat 交给 cmd.exe 执行，中文必须用 GBK，否则显示成乱码；
    .ps1 交给 PowerShell 5.1，必须带 UTF-8 BOM，否则中文同样乱码；
    文本统一 CRLF，避免记事本打开是一整行。
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
import zipfile

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
PKG_DIR = os.path.join(BASE_DIR, 'packaging')


def source_agent_version():
    """从 comm_manager.py 读 AGENT_VERSION，作为 exe 的期望版本。"""
    path = os.path.join(BASE_DIR, 'agent', 'comm', 'comm_manager.py')
    with open(path, encoding='utf-8') as f:
        for line in f:
            m = re.match(r"\s*AGENT_VERSION\s*=\s*['\"]([^'\"]+)['\"]", line)
            if m:
                return m.group(1)
    raise SystemExit('无法从 comm_manager.py 解析 AGENT_VERSION')


def probe_exe_version(exe_path, timeout=90):
    """
    执行 exe 的 --version 取权威版本号（输出形如 "xdr-agent-win 2.5.1"）。

    为什么不在 exe 里 grep 版本字符串或特性关键字：
    PyInstaller 会把 Python 模块压进 PYZ 归档（zlib），明文根本不在二进制里。
    实测新版 exe `grep X-Enroll-Secret` 是 MISSING，但 PYZ 解出来明明有 ——
    用 grep 判断"新代码有没有打进去"会给出**假阴性**，
    和 Linux 侧"搜版本串给出假阳性"是同一类错误：拿二进制字节当真相。
    唯一可靠的方式是让程序自己报版本。
    """
    try:
        r = subprocess.run([exe_path, '--version'], capture_output=True,
                           text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return None, '--version 超时'
    out = ((r.stdout or '') + (r.stderr or '')).strip()
    m = re.search(r'\b(\d+\.\d+\.\d+)\b', out)
    if not m:
        return None, f'无法解析版本: {out[:200]}'
    return m.group(1), out.splitlines()[0] if out else ''


# 两条产线：Win10 版用 Python 3.12，Win7 版用 Python 3.8（详见 README-win7.txt 与 spec 注释）
VARIANTS = {
    'win10': {
        'dist': os.path.join(BASE_DIR, 'dist'),
        'zip': 'xdr-agent-win.zip',
        'readme': 'README.txt',
    },
    'win7': {
        'dist': os.path.join(BASE_DIR, 'dist-win7'),
        'zip': 'xdr-agent-win7.zip',
        'readme': 'README-win7.txt',
    },
}

# (zip 内文件名, 源文件名, 目标编码)
EXTRA_FILES = [
    ('install-service.bat', 'install-service.bat', 'gbk'),
    ('uninstall-service.bat', 'uninstall-service.bat', 'gbk'),
    ('collect-user-info.bat', 'collect-user-info.bat', 'gbk'),
    ('service.ps1', 'service.ps1', 'utf-8-sig'),
]


def build_config_text(server_url, enroll_secret=''):
    """生成分发包内的 config.yaml

    优先用 packaging/config.template.yaml（带逐项注释的下发模板），而不是源码树里的
    config.yaml：后者是运行态文件，会被 Agent 回写、也容易被 yaml.dump 冲掉注释，
    直接拿来分发会让终端使用者看不懂 comm.proxy / trust_env 这些关键开关。
    无论用哪份模板，都会清空身份、写入服务端地址，防止把本机 agent_id 带出去。

    这里用行级正则逐项替换，**不用** yaml.safe_load + yaml.dump 往返：
    那会把注释、字段顺序、空行全冲掉，而这份配置的价值有一半在注释里。

    :param enroll_secret: 非空则写入 agent.enroll_secret；空则显式清空。
        服务端默认 XDR_ALLOW_UNAUTH_REGISTER=false，空密钥 = 所有终端注册失败，
        终端侧只表现为"装上了但平台看不到"，所以是否为空必须在打包时打印出来。
    """
    path = os.path.join(PKG_DIR, 'config.template.yaml')
    if not os.path.exists(path):
        path = os.path.join(BASE_DIR, 'config.yaml')
    with open(path, 'r', encoding='utf-8') as f:
        text = f.read()

    text = re.sub(r'^(\s*agent_id:\s*).*$', r'\1""', text, flags=re.M)
    text = re.sub(r'^(\s*server_url:\s*).*$', r'\1' + server_url, text, flags=re.M)
    text = re.sub(r'^(\s*re_register:\s*).*$', r'\1false', text, flags=re.M)

    secret_value = "'%s'" % enroll_secret if enroll_secret else '""'
    if re.search(r'^\s*enroll_secret:', text, flags=re.M):
        text = re.sub(r'^(\s*enroll_secret:\s*).*$', r'\1' + secret_value, text, flags=re.M)
    else:
        # 模板没这个字段时补在 agent: 段第一行——install-service.bat 的
        # 替换逻辑要求该行存在，字段missing会让密钥注入静默失效
        text = re.sub(r'^(agent:\s*)$', r'\1\n  enroll_secret: ' + secret_value,
                      text, count=1, flags=re.M)
    return text


def read_script(path, encoding):
    # 源文件已带 UTF-8 BOM，用 utf-8-sig 解码可自动剥离，避免打包时出现双 BOM
    with open(path, 'rb') as f:
        text = f.read().decode('utf-8-sig')
    # 统一 CRLF，避免记事本里挤成一行
    text = text.replace('\r\n', '\n').replace('\n', '\r\n')
    return text.encode(encoding)


def main():
    parser = argparse.ArgumentParser(description='打包 Windows 探针 zip')
    parser.add_argument('--variant', choices=sorted(VARIANTS), default='win10',
                        help='产线：win10（Python 3.12）/ win7（Python 3.8，不含 scapy）')
    parser.add_argument('--server-url', default='http://127.0.0.1:8000',
                        help='写入 config.yaml 的服务端地址')
    parser.add_argument('--enroll-secret', default='',
                        help='写入 config.yaml 的 agent.enroll_secret；'
                             '不传则写空（终端将无法注册，服务端默认 fail-closed）')
    parser.add_argument('--secret-file', default='',
                        help='从文件读密钥（末尾换行会被去掉）。'
                             '优先级高于 --enroll-secret；建议用它避免密钥进 shell 历史')
    parser.add_argument('--out', default='',
                        help='zip 输出路径，默认按产线放在对应 dist 目录')
    parser.add_argument('--copy-to', action='append', default=[],
                        help='额外复制一份到指定目录（可重复）')
    args = parser.parse_args()

    secret = args.enroll_secret
    if args.secret_file:
        with open(args.secret_file, 'r', encoding='utf-8') as f:
            secret = f.read().strip()

    # 密钥为空的后果必须当场说清：服务端默认 XDR_ALLOW_UNAUTH_REGISTER=false，
    # 空密钥会让所有终端注册失败，而终端侧只表现为"装上了但平台看不到"。
    if not secret:
        print('[!] 未提供注册密钥，包内 enroll_secret 为空。')
        print('    终端装完后需手工在 config.yaml 填 enroll_secret，'
              '否则注册会被服务端拒绝（401 注册凭证无效）。')
    elif len(secret) < 16:
        print('[!] 警告：密钥只有 %d 字符，服务端会打 ERROR 日志'
              '（短密钥可被字典枚举）' % len(secret))

    variant = VARIANTS[args.variant]
    dist_dir = variant['dist']
    exe_path = os.path.join(dist_dir, 'xdr-agent-win.exe')
    zip_name = variant['zip']
    readme = variant['readme']
    out = os.path.abspath(args.out or os.path.join(dist_dir, zip_name))

    extra_files = EXTRA_FILES + [('README.txt', readme, 'utf-8-sig')]

    if not os.path.exists(exe_path):
        print('[-] 未找到 %s，请先执行 PyInstaller 打包' % exe_path)
        print('    Win10: python -m PyInstaller xdr-agent-win.spec')
        print('    Win7 : set XDR_TARGET=win7 && E:\\py38\\python.exe -m PyInstaller '
              'xdr-agent-win.spec --distpath dist-win7 --workpath build-win7')
        return 1

    # 打之前先确认 exe 与源码同批，否则打出来的是旧代码（v2.16.1 踩过：
    # Linux 侧包停在 3.1.0，Windows 侧停在 2.5.0，页面上完全看不出来）
    src_ver = source_agent_version()
    exe_ver, exe_line = probe_exe_version(exe_path)
    print('[i] 源码 AGENT_VERSION = %s' % src_ver)
    if exe_ver is None:
        print('[!] 无法探测 exe 版本（%s），跳过一致性检查' % exe_line)
    elif exe_ver != src_ver:
        print('[-] exe 版本 %s ≠ 源码 %s —— 请先重新 PyInstaller 打包再分发' % (exe_ver, src_ver))
        print('    当前 exe: %s' % exe_path)
        return 2
    else:
        print('[+] exe 版本 %s 与源码一致（%s）' % (exe_ver, exe_line))

    for name, src, _ in extra_files:
        if not os.path.exists(os.path.join(PKG_DIR, src)):
            print('[-] 缺少打包素材: %s' % os.path.join(PKG_DIR, src))
            return 1

    os.makedirs(os.path.dirname(out), exist_ok=True)
    if os.path.exists(out):
        os.remove(out)

    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        # zip 内 exe 一律叫 xdr-agent-win.exe：安装脚本、计划任务、升级替换都按这个名字走，
        # 两个产线只在分发包名与 README 上区分。
        z.write(exe_path, 'xdr-agent-win.exe')
        z.writestr('config.yaml', build_config_text(args.server_url, secret))
        for name, src, enc in extra_files:
            z.writestr(name, read_script(os.path.join(PKG_DIR, src), enc))

    size = os.path.getsize(out)
    print('[+] 已生成 %s（%.1f MB，产线 %s）' % (out, size / 1024.0 / 1024.0, args.variant))

    with zipfile.ZipFile(out) as z:
        print('    内容:')
        for info in z.infolist():
            print('      %-24s %10d B' % (info.filename, info.file_size))

    for target_dir in args.copy_to:
        target_dir = os.path.abspath(target_dir)
        if not os.path.isdir(target_dir):
            print('[!] 跳过不存在的目录: %s' % target_dir)
            continue
        dst = os.path.join(target_dir, zip_name)
        if os.path.abspath(dst) == os.path.abspath(out):
            # 产物目录本身就是目标目录（win10 产线默认在 dist/），复制等于自己拷自己
            continue
        shutil.copy2(out, dst)
        print('[+] 已复制到 %s' % dst)

    return 0


if __name__ == '__main__':
    sys.exit(main())
