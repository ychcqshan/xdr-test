# -*- coding: utf-8 -*-
"""运行环境能力探测

为什么单独抽一个模块：
    探针要同时出「Windows 10 产线」与「Windows 7 产线」两份产物，同一份源码
    在两个系统上能用的能力并不一样（4688 有没有命令行、4104 有没有脚本块日志、
    Npcap 能不能装）。把这些差异集中在 capabilities() 里，启动流程只问「能不能」，
    不再散落着 sys.getwindowsversion() 判断。

约定：
    - 只做「探测」，不做「开关」。要不要用某项能力仍由 config.yaml 决定；
    - 探测失败一律降级为 False，绝不让 Agent 因为探测本身起不来；
    - 能力与降级原因必须随心跳上报，现场才能区分「确实没有」和「采集失败」。
"""
import logging
import os
import platform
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
    """Npcap / WinPcap 是否安装（只看驱动文件是否存在，不实际打开网卡）

    必须同时查 System32 与 SysWOW64：
        64 位系统上 Npcap 会按安装包位数分别落盘。如果探针是 32 位产物跑在
        64 位系统上（Win7 产线就是这种组合），Windows 的文件系统重定向会让
        进程"看到"的 System32 实际是 SysWOW64，而 Npcap 安装器可能只往真正的
        System32 写了 wpcap.dll —— 只查一条路径就会得出"Npcap 未安装"的
        错误结论，进而把流量能力整体关掉（页面表现：流量永远为空，
        而系统里 Npcap 明明装着）。
    """
    if not is_windows():
        return True
    system_root = os.environ.get('SystemRoot', r'C:\Windows')
    candidates = [
        os.path.join(system_root, 'System32', 'Npcap', 'wpcap.dll'),
        os.path.join(system_root, 'System32', 'wpcap.dll'),
        os.path.join(system_root, 'SysWOW64', 'Npcap', 'wpcap.dll'),
        os.path.join(system_root, 'SysWOW64', 'wpcap.dll'),
    ]
    if any(os.path.exists(p) for p in candidates):
        return True
    logger.warning("未在 System32/SysWOW64 找到 wpcap.dll，Npcap 可能未安装")
    return False


def _read_os_release() -> dict:
    """读取 /etc/os-release（Linux 发行版识别，供麒麟/统信/欧拉映射）"""
    data = {}
    path = '/etc/os-release'
    if not os.path.exists(path):
        return data
    try:
        with open(path, 'r', encoding='utf-8', errors='ignore') as f:
            for raw in f:
                line = raw.strip()
                if not line or line.startswith('#') or '=' not in line:
                    continue
                key, value = line.split('=', 1)
                data[key.strip()] = value.strip().strip('"').strip("'")
    except Exception:
        pass
    return data


def os_type() -> str:
    """上报用 osType：Windows 保持 WINDOWS；Linux 细分为 KYLIN/UOS/EULER/LINUX"""
    if is_windows():
        return 'WINDOWS'
    if sys.platform.startswith('linux'):
        rel = _read_os_release()
        ident = (rel.get('ID') or '').lower()
        like = (rel.get('ID_LIKE') or '').lower()
        if ident == 'kylin' or 'kylin' in like:
            return 'KYLIN'
        if ident in ('uos', 'deepin', 'uniontech') or 'uos' in like:
            return 'UOS'
        if ident in ('openeuler', 'euler', 'euleros') or 'euler' in ident or 'euler' in like:
            return 'EULER'
        return 'LINUX'
    return platform.system().upper()


def os_version() -> str:
    """上报用 osVersion：Linux 返回发行版版本而非内核版本；Windows 保持原值"""
    if is_windows():
        return platform.version()
    if sys.platform.startswith('linux'):
        rel = _read_os_release()
        return rel.get('VERSION_ID') or rel.get('VERSION') or platform.release()
    return platform.version()


def os_pretty_name() -> str:
    if sys.platform.startswith('linux'):
        rel = _read_os_release()
        return rel.get('PRETTY_NAME') or rel.get('NAME') or platform.platform()
    return platform.platform()


def cpu_arch() -> str:
    """归一化架构名，避免不同系统上报 AMD64/amd64/x86_64 混杂"""
    machine = (platform.machine() or '').lower()
    mapping = {
        'amd64': 'x86_64', 'x86_64': 'x86_64', 'x64': 'x86_64',
        'arm64': 'arm64', 'aarch64': 'arm64',
        'loongarch64': 'loongarch64', 'loong64': 'loongarch64',
    }
    return mapping.get(machine, machine or 'unknown')


def capabilities() -> dict:
    """当前终端可用的检测能力，键名直接用在启动日志、心跳与自检输出里"""
    win_ver = windows_version()
    win7 = is_windows() and win_ver < _WIN8
    linux = sys.platform.startswith('linux')
    caps = {
        'os': 'windows' if is_windows() else (os_type().lower() if linux else sys.platform),
        'osType': os_type(),
        'osVersion': os_version() if linux else ('%d.%d' % win_ver if is_windows() else ''),
        'kernel': platform.release() if linux else '',
        'arch': cpu_arch(),
        'win7': win7,
        # 4688 命令行：Win10 / Server 2016 起才有，Win7 只有进程名
        'commandLine': (not is_windows()) or win_ver >= (10, 0),
        # 4104 脚本块日志：需 PS 5.0+ 与组策略，Win7 出厂是 PS 2.0
        'scriptBlockLog': (not is_windows()) or win_ver >= _WIN8,
        # 流量监听：scapy + Npcap（新版 Npcap 已不支持 Win7）
        'traffic': _scapy_ready() and _npcap_ready(),
        # 安全日志读取（4624 登录 / 4688 进程创建）需要管理员或 SYSTEM
        'securityLog': True,
        # USB 管控仅 Windows 注册表路径实现，Linux 明确标注不支持，避免策略假生效
        'usbControl': is_windows(),
        # 命令审计来源：4688（Win10+）、仅进程名（Win7）、auditd（Linux）
        'commandAudit': ('auditd' if linux else ('4688' if win_ver >= (10, 0) else 'process_name_only')),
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
    if not c['usbControl']:
        parts.append('USB 管控不支持（非 Windows）')
    head = '%s %s' % (c['os'], c['osVersion'] or '-')
    if not parts:
        return head + ' | 全能力'
    return head + ' | 降级: ' + '；'.join(parts)
