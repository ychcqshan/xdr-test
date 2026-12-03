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


def run_text(cmd, shell=False, timeout=None, stderr=subprocess.DEVNULL):
    """
    执行命令并返回解码后的文本。

    与 subprocess.check_output(..., text=True) 行为一致，但解码是显式且容错的。
    命令失败（非零退出码）时仍按 check_output 语义抛 CalledProcessError。
    """
    raw = subprocess.check_output(
        cmd,
        shell=shell,
        timeout=timeout,
        stderr=stderr,
        # 明确要 bytes，解码交给 decode_output
        text=False,
    )
    return decode_output(raw)
