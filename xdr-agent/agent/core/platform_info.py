# -*- coding: utf-8 -*-
"""运行环境能力探测

为什么单独抽一个模块：
    探针要同时出「Windows 10 产线」与「Windows 7 产线」两份产物，同一份源码
    在两个系统上能用的能力并不一样（4688 有没有命令行、4104 有没有脚本块日志、
    Npcap 能不能装）。把这些差异集中在 capabilities() 里，启动流程只问「能不能」，
    不再散落着 sys.getwindowsversion() 判断。

约定：
    - 只做「探测」，不做「开关」。要不要用某项能力仍由 config.yaml 决定；
    - 探测失败一律降级为 False，绝不让 Agent 因为探测本身起不来。
"""
import logging
import os
import sys

logger = logging.getLogger(__name__)

# (major, minor) —— Windows 7 / Server 2008 R2 都是 6.1
_WIN7 = (6, 1)
# 4688 的 CommandLine 字段、4104 的脚本块日志能力线：Windows 8 / Server 2012 (6.2)
_WIN8 = (6, 2)


def windows_version() -> tuple:
    """返回 (major, minor)，非 Windows 返回 (0, 0)"""
    if sys.platform != 'win32':
        return (0, 0)
    try:
        ver = sys.getwindowsversion()
        return (ver.major, ver.minor)
    except Exception:
        return (0, 0)


def is_windows() -> bool:
    return sys.platform == 'win32'


def is_win7_or_older() -> bool:
    """Windows 7 / Server 2008 R2 及更早"""
    if not is_windows():
        return False
    return windows_version() < _WIN8


def _scapy_ready() -> bool:
    """scapy 是否可导入（Win7 产线刻意不打包，见 xdr-agent-win.spec）"""
    try:
        from agent.collector.traffic_collector import SCAPY_AVAILABLE
        return bool(SCAPY_AVAILABLE)
    except Exception:
        return False


def _npcap_ready() -> bool:
    """Npcap / WinPcap 是否安装（只看驱动文件是否存在，不实际打开网卡）"""
    if not is_windows():
        return True
    system_root = os.environ.get('SystemRoot', r'C:\Windows')
    candidates = [
        os.path.join(system_root, 'System32', 'Npcap', 'wpcap.dll'),
        os.path.join(system_root, 'System32', 'wpcap.dll'),
    ]
    return any(os.path.exists(p) for p in candidates)


def capabilities() -> dict:
    """当前终端可用的检测能力，键名直接用在启动日志与自检输出里"""
    win_ver = windows_version()
    win7 = is_windows() and win_ver < _WIN8
    caps = {
        'os': 'windows' if is_windows() else ('linux' if sys.platform.startswith('linux') else sys.platform),
        'osVersion': '%d.%d' % win_ver if is_windows() else '',
        'win7': win7,
        # 4688 命令行：Win10 / Server 2016 起才有，Win7 只有进程名
        'commandLine': (not is_windows()) or win_ver >= (10, 0),
        # 4104 脚本块日志：需 PS 5.0+ 与组策略，Win7 出厂是 PS 2.0
        'scriptBlockLog': (not is_windows()) or win_ver >= _WIN8,
        # 流量监听：scapy + Npcap（新版 Npcap 已不支持 Win7）
        'traffic': _scapy_ready() and _npcap_ready(),
        # 安全日志读取（4624 登录 / 4688 进程创建）需要管理员或 SYSTEM
        'securityLog': True,
    }
    return caps


def capability_summary() -> str:
    """给日志/自检用的一行摘要，例如
    windows 6.1 | Win7降级: 命令行=否 4104=否 流量=否
    """
    c = capabilities()
    parts = []
    if not c['commandLine']:
        parts.append('命令行规则不可用（4688 无 CommandLine）')
    if not c['scriptBlockLog']:
        parts.append('4104 脚本块日志不可用')
    if not c['traffic']:
        parts.append('流量监听不可用（scapy/Npcap 缺失）')
    head = '%s %s' % (c['os'], c['osVersion'] or '-')
    if not parts:
        return head + ' | 全能力'
    return head + ' | 降级: ' + '；'.join(parts)
