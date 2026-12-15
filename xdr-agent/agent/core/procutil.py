"""
子进程输出解码工具

背景：Windows 上 `ipconfig` / `wevtutil` / `net user` 等系统命令默认按控制台代码页
（简体中文为 GBK）输出，而某些运行环境（PYTHONUTF8、打包后的 PyInstaller 运行时）
会把 subprocess 的 text 模式固定成 UTF-8，直接 `text=True` 就会在读取线程里抛
UnicodeDecodeError —— 该异常发生在后台线程，不会让主流程报错，但采集结果会整段丢失，
且日志里只留一个无上下文的 Traceback。

这里统一先按 UTF-8 解，失败再按 GBK 解，最后兜底替换非法字节，保证永不抛错。
"""
import locale
import subprocess
import sys


def _candidate_encodings():
    """按优先级返回候选编码，去重且跳过空值"""
    encodings = ['utf-8']
    try:
        preferred = locale.getpreferredencoding(False)
        if preferred:
            encodings.append(preferred)
    except Exception:
        pass
    encodings.extend(['gbk', 'mbcs'])
    seen = []
    for enc in encodings:
        if enc and enc.lower() not in [s.lower() for s in seen]:
            seen.append(enc)
    return seen


def decode_output(raw):
    """bytes -> str，多编码回退，绝不抛 UnicodeDecodeError"""
    if not raw:
        return ''
    if isinstance(raw, str):
        return raw
    for enc in _candidate_encodings():
        try:
            return raw.decode(enc)
        except (UnicodeDecodeError, LookupError):
            continue
    return raw.decode('utf-8', errors='replace')


def _kill_process_tree(proc):
    """超时后连同子进程一起结束。

    只 kill 父进程在 Windows 上会留下 powershell 拉起的子命令继续占着管道，
    communicate() 仍会阻塞；Linux 上则尽力 kill 进程组。这里统一走 taskkill /T。
    """
    if sys.platform == 'win32':
        try:
            subprocess.run(
                ['taskkill', '/F', '/T', '/PID', str(proc.pid)],
                timeout=5,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        except Exception:
            pass
    try:
        proc.kill()
    except Exception:
        pass


def run_text(cmd, shell=False, timeout=None, stderr=subprocess.DEVNULL):
    """
    执行命令并返回解码后的文本。

    与 subprocess.check_output(..., text=True) 行为一致，但解码是显式且容错的。
    命令失败（非零退出码）时仍按 check_output 语义抛 CalledProcessError。
    指定 timeout 时超时会结束整棵子进程树并抛 subprocess.TimeoutExpired，
    不会留下僵死子进程把采集线程挂住。
    """
    proc = subprocess.Popen(
        cmd,
        shell=shell,
        stdout=subprocess.PIPE,
        stderr=stderr,
    )
    try:
        out, _ = proc.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        _kill_process_tree(proc)
        try:
            proc.communicate(timeout=2)
        except Exception:
            pass
        raise
    if proc.returncode != 0:
        raise subprocess.CalledProcessError(proc.returncode, cmd)
    return decode_output(out)


def run_powershell(script, timeout=15):
    """统一带 -NoProfile -NonInteractive -ExecutionPolicy Bypass 的 PowerShell 调用。

    Win7 出厂是 PowerShell 2.0：不带这些参数时启动要读用户配置、遇到执行策略受限会
    直接失败；所有调用点都显式带参，避免行为随机器策略漂移。超时统一由 run_text 处理。
    """
    return run_text(
        ['powershell', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass',
         '-Command', script],
        timeout=timeout,
    )
