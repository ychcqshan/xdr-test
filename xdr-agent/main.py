"""
XDR Agent 主入口 - Phase 2 (Advanced Detection & Enriched Collection)
"""
import json
import logging
import os
import platform
import signal
import subprocess
import sys
import threading
import time
import psutil

# ---------------------------------------------------------
# 全局静默配置：防止打包后调用系统命令（如 ipconfig）弹出 CMD 黑框
# ---------------------------------------------------------
_original_popen_init = subprocess.Popen.__init__

def _patched_popen_init(self, *args, **kwargs):
    # 判系统必须用 sys.platform，不能用 platform.system()：
    # Python 3.8 的 platform.system() 在 Windows 上会执行 `ver` 命令探测版本，
    # 即"Popen → platform.system() → Popen"，与本补丁形成无限递归（打包后表现为启动即崩）。
    if sys.platform == 'win32':
        if 'creationflags' not in kwargs:
            kwargs['creationflags'] = 0x08000000  # CREATE_NO_WINDOW
    _original_popen_init(self, *args, **kwargs)

subprocess.Popen.__init__ = _patched_popen_init
# ---------------------------------------------------------

# ---------------------------------------------------------
# 单实例互斥：同一台终端只允许一个采集进程
#
# 为什么必须做：计划任务的 MultipleInstancesPolicy 只挡住"任务再起一个"，
# 用户手工双击 exe、或升级时"旧进程还没退 + 新进程已启动"都会造成双开。
# 双开的后果是 cache.db 被两个进程抢写（日志里的 database is locked）、
# 同一台终端上报两份数据，抓包句柄也会互相干扰导致流量采不到。
# ---------------------------------------------------------
_instance_handle = None
_instance_error = ''


def _extract_arg(argv, flag: str):
    """取 `--flag value` 形式的参数值，没有则返回 None"""
    try:
        idx = argv.index(flag)
        if idx + 1 < len(argv):
            return argv[idx + 1]
    except ValueError:
        pass
    return None


def _acquire_single_instance() -> bool:
    """拿单实例锁；已有实例在跑返回 False。非 Windows 降级为文件锁。"""
    global _instance_handle, _instance_error
    try:
        if sys.platform == 'win32':
            import ctypes
            from ctypes import wintypes

            # 必须显式声明类型：默认 c_int 会把 64 位 HANDLE 截断，CloseHandle/GetLastError
            # 会作用到错误句柄上；原实现未声明，属于 64 位上的句柄截断隐患。
            kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
            kernel32.CreateMutexW.argtypes = [wintypes.LPVOID, wintypes.BOOL, wintypes.LPCWSTR]
            kernel32.CreateMutexW.restype = wintypes.HANDLE
            kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
            kernel32.CloseHandle.restype = wintypes.BOOL
            kernel32.GetLastError.argtypes = []
            kernel32.GetLastError.restype = wintypes.DWORD

            ERROR_ALREADY_EXISTS = 183
            # 互斥量按安装目录隔离：同一安装目录（服务 + 手工双击/计划任务）仍互斥，
            # 不同目录的探针（如测试副本与已安装版）不会互相挡住。
            try:
                import hashlib
                base_key = hashlib.md5(get_base_path().lower().encode('utf-8')).hexdigest()[:12]
            except Exception:
                base_key = 'default'
            mutex_suffix = f'XDR-Agent-SingleInstance-{base_key}'
            # Global\\ 覆盖所有会话（SYSTEM 服务 + 用户手工启动）；
            # 普通用户没有 SeCreateGlobalPrivilege 时退回本会话命名空间。
            for name in (f'Global\\{mutex_suffix}', f'Local\\{mutex_suffix}'):
                handle = kernel32.CreateMutexW(None, wintypes.BOOL(True), name)
                err = ctypes.get_last_error() or kernel32.GetLastError()
                if not handle:
                    _instance_error = f'CreateMutexW({name}) 失败, GetLastError={err}'
                    continue
                if err == ERROR_ALREADY_EXISTS:
                    kernel32.CloseHandle(handle)
                    return False
                _instance_handle = handle
                return True
            # 连互斥量都建不出来：不阻断启动，宁可重复也不要起不来
            return True

        import fcntl
        from agent.core.config import get_base_path
        lock_path = os.path.join(get_base_path(), 'agent.lock')
        _instance_handle = open(lock_path, 'w')
        try:
            fcntl.flock(_instance_handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return True
        except OSError:
            return False
    except Exception as e:
        _instance_error = str(e)
        return True


from apscheduler.schedulers.blocking import BlockingScheduler
from datetime import datetime, timedelta

from agent.core.config import load_config, get_config, get_agent_id, set_agent_id, save_config, get_int, get_bool, get_value, validate_config, get_base_path, get_server_url
from agent.core.logger import setup_logger
from agent.core.platform_info import (
    capabilities as detect_capabilities, capability_summary,
    os_type as detect_os_type, os_version as detect_os_version,
    os_pretty_name as detect_os_pretty_name, cpu_arch as detect_cpu_arch,
)
from agent.core import health as collector_health

# 启动时就固定下来：Win7 与 Win10 的可用检测能力不同，运行期不会变
DETECT_CAPS = detect_capabilities()

from agent.collector.process_collector import ProcessCollector
from agent.collector.host_collector import HostCollector
from agent.collector.port_collector import PortCollector
from agent.collector.extra_collectors import ExtraCollector
from agent.collector.traffic_collector import TrafficCollector
from agent.collector.forensic_collector import ForensicCollector
from agent.comm.comm_manager import CommManager, AGENT_VERSION
from agent.core.incremental_manager import IncrementalManager
from agent.core.netinfo import primary_network
from agent.comparator.baseline_reporter import BaselineReporter
from agent.policy.policy_sync import PolicySync
from agent.compliance.checker import ComplianceChecker

from agent.detector.ransomware import RansomwareDetector
from agent.detector.command_monitor import CommandMonitor
from agent.detector.usb_control import UsbControl
from agent.detector.signature_matcher import SignatureMatcher
from agent.detector.event_detector import EventDetector
from agent.core.watchdog import AgentWatchdog
from agent.upgrade.updater import UpgradeManager

logger: logging.Logger = None
comm: CommManager = None
incremental: IncrementalManager = None
matcher: SignatureMatcher = None
baseline_reporter: BaselineReporter = None
policy_sync: PolicySync = None
compliance_checker: ComplianceChecker = None
upgrade_mgr: UpgradeManager = None

# 实例列表
collectors = []
detectors = []
traffic_collector: TrafficCollector = None
forensic_collector: ForensicCollector = None
watchdog: AgentWatchdog = None
# 优雅退出与看门狗主动重启用
_scheduler = None
_stoppables = []
_shutdown_reason = ''
_cleaned = False

SEVERITY_ORDER = {'LOW': 1, 'MEDIUM': 2, 'HIGH': 3, 'CRITICAL': 4}


def _cleanup():
    """统一退出清理：停调度器 → 停检测/嗅探 → 停看门狗 → 刷新日志。"""
    global _cleaned
    if _cleaned:
        return
    _cleaned = True
    try:
        if _scheduler is not None:
            try:
                _scheduler.shutdown(wait=False)
            except Exception:
                pass
        for obj in reversed(_stoppables):
            try:
                obj.stop()
            except Exception as e:
                if logger:
                    logger.debug(f"停止模块 {type(obj).__name__} 出错: {e}")
        if watchdog is not None:
            try:
                watchdog.stop()
            except Exception:
                pass
        if comm is not None:
            # 仅关闭当前线程 session；缓存事件已在写入时落库，无需网络刷出
            try:
                comm.session.close()
            except Exception:
                pass
        if logger:
            logger.info("XDR Agent 已优雅退出")
        logging.shutdown()
    except Exception:
        pass


def _request_shutdown(reason: str):
    """请求优雅退出（信号或看门狗触发）。

    BlockingScheduler 阻塞在 start()，从看门狗线程调用 shutdown(wait=False)
    会让 start() 返回，主流程进入 finally 清理；此时不能再等网络补传。
    """
    global _shutdown_reason
    _shutdown_reason = reason
    if logger:
        logger.warning(f"收到退出请求: {reason}")
    sched = _scheduler
    if sched is not None:
        try:
            sched.shutdown(wait=False)
        except Exception as e:
            if logger:
                logger.error(f"停止调度器失败: {e}")
    else:
        raise SystemExit(0)


def _handle_shutdown_signal(signum, frame):
    """SIGTERM/SIGINT/SIGBREAK 统一走优雅退出路径（systemd 默认发 SIGTERM）"""
    try:
        if logger:
            logger.info(f"收到退出信号 {signum}，开始优雅退出...")
    except Exception:
        pass
    raise SystemExit(0)


def _install_signal_handlers():
    signals = [getattr(signal, 'SIGTERM', None), getattr(signal, 'SIGINT', None),
               getattr(signal, 'SIGBREAK', None)]
    for sig in signals:
        if sig is None:
            continue
        try:
            signal.signal(sig, _handle_shutdown_signal)
        except Exception as e:
            if logger:
                logger.debug(f"注册信号 {sig} 处理失败: {e}")


def _summarize_collector(name: str, data):
    """把采集结果归一化成 (status, count, reason) 供心跳上报"""
    if not isinstance(data, dict):
        return ('ok' if data else 'empty', 0, '')
    if data.get('error'):
        return ('failed', 0, str(data.get('error')))
    degraded = data.get('degraded') or []
    if name == 'EXTRA':
        count = sum(len(data.get(k) or []) for k in ('softwares', 'usb_devices', 'logins'))
    elif name == 'PROCESS':
        count = len(data.get('processes') or [])
    elif name == 'NETWORK':
        count = len(data.get('ports') or [])
    elif name == 'TRAFFIC':
        count = len(data.get('connections') or []) + len(data.get('dns') or [])
    elif name == 'HOST':
        count = (1 if (data.get('memory') or {}).get('total') else 0) + len(data.get('disks') or [])
    else:
        count = len(data.get('items') or []) if 'items' in data else 1
    if degraded:
        return ('degraded', count, '; '.join(str(x) for x in degraded)[:300])

    # TRAFFIC 要单独判：count==0 有两种完全不同的成因，不能都报 'empty'
    #   ① 抓包线程死了/没绑上网卡 → 这是故障，必须显式报出来（否则页面上和
    #      "终端确实没外联"长得一模一样，运维无从判断）；
    #   ② 线程活着但这一周期真的没抓到包 → 才是正常的 empty。
    # 老实现把两种情况都归成 ('empty', 0, '')，reason 还是空串，
    # 导致 Watchdog 和页面都看不出抓包线程已经僵死。
    if name == 'TRAFFIC':
        if data.get('snifferAlive') is False:
            err = str(data.get('snifferError') or '').strip() or '嗅探线程未运行'
            return ('failed', count, f'抓包不可用: {err}'[:300])
        if count == 0:
            iface = data.get('snifferIface') or '默认网卡'
            seen = data.get('packetsSeen')
            hint = f'网卡 {iface} 本周期无会话'
            if isinstance(seen, int):
                hint += f'（累计收包 {seen}）'
            return ('empty', 0, hint[:300])
        return ('ok', count, '')

    if count == 0:
        return ('empty', 0, '')
    return ('ok', count, '')


def _record_collector_health(name: str, data):
    status, count, reason = _summarize_collector(name, data)
    collector_health.record(name, status, count, reason)


def report_alert(alert):
    """告警上报回调：统一分级与降噪后交给通信层"""
    # 命令检测已在 CommandMonitor 内按规则分级，这里只对未分级的旧路径做特征库补标
    if alert.get("type") == "COMMAND_EXEC" and not alert.get("rule_id"):
        match_res = matcher.match(alert.get("cmd", ""))
        if match_res:
            alert["severity"] = match_res.get("severity", "MEDIUM")
            alert["rule_name"] = match_res.get("name")
            alert["message"] = f"Match Attack Rule: {match_res.get('name')}"

    severity = str(alert.get("severity", "MEDIUM")).upper()
    if severity not in SEVERITY_ORDER:
        severity = "MEDIUM"

    # 低于阈值的检测结果只留本地日志，避免 PowerShell 4104 之类的低危事件灌满告警台
    min_level = str(get_value('detector.alert.min_level') or 'MEDIUM').upper()
    if SEVERITY_ORDER[severity] < SEVERITY_ORDER.get(min_level, 2):
        logger.info(f"忽略低危检测事件[{severity}]: {alert.get('type')} {alert.get('rule_name') or ''}")
        return

    logger.warning(f"检测到风险事件[{severity}]: {alert.get('type')} {alert.get('rule_name') or ''}")
    comm.report_event(
        event_type="ALERT",
        event_data=alert,
        priority="CRITICAL" if severity == "CRITICAL" else "HIGH"
    )


def collect_and_report():
    """执行采集并上报"""
    for collector in collectors:
        if collector is None:
            continue
        try:
            name = collector.name()
        except Exception as e:
            logger.error(f"采集器名称读取异常: {e}")
            continue
        if watchdog:
            # 带上本模块的执行周期：采集间隔由配置决定，不能假定等于全局 450s 阈值。
            # 这里必须现读配置——collect_and_report 定义在 main() 之前，而 collect_interval
            # 是 main() 内的局部变量，直接引用会 NameError（首次上报就炸过）。
            watchdog.heartbeat(f"Collector_{name}",
                               get_int('collector.asset_interval', minimum=10))
        try:
            data = collector.collect()
            if not data:
                collector_health.record(name, 'empty', 0, '')
                continue

            # 1. 进程数据统一对齐 Backend (camelCase)
            if name == 'PROCESS':
                key_fields = ['pid', 'name', 'createTime']
                raw_items = data.get("processes", [])
                items = []
                for p in raw_items:
                    items.append({
                        "pid": p.get("pid"),
                        "name": p.get("name"),
                        "createTime": p.get("createTime"),
                        "username": p.get("username"),
                        "cpuPercent": p.get("cpuPercent"),
                        "path": p.get("path", "")
                    })

                report_type, diff_items = incremental.get_diff(name, items, key_fields)
                if report_type != "NONE":
                    comm.report_event(event_type=name, event_data={'items': diff_items, 'reportType': report_type}, priority='LOW')

                # 基线比对用全量数据，不受增量上报影响
                if baseline_reporter:
                    baseline_reporter.offer('PROCESS', items)
                _record_collector_health(name, data)

            # 2. 网络数据统一对齐 Backend (camelCase)
            elif name == 'NETWORK':
                key_fields = ['protocol', 'localAddr', 'remoteAddr', 'pid']
                raw_items = data.get("ports", [])
                items = []
                for p in raw_items:
                    items.append({
                        "protocol": p.get("protocol"),
                        "localAddr": p.get("localAddr"),
                        "remoteAddr": p.get("remoteAddr"),
                        "pid": p.get("pid"),
                        "status": p.get("status"),
                        # 基线 PORT 按 port|protocol 比对，processName 仅供画像展示
                        "processName": p.get("processName", "")
                    })

                report_type, diff_items = incremental.get_diff(name, items, key_fields)
                if report_type != "NONE":
                    comm.report_event(event_type=name, event_data={'items': diff_items, 'reportType': report_type}, priority='LOW')

                if baseline_reporter:
                    baseline_reporter.offer('PORT', items)
                _record_collector_health(name, data)

            elif name == 'EXTRA':
                _record_collector_health(name, data)
                # 拆分为独立事件并分别走增量比对
                if 'softwares' in data and data['softwares']:
                    sw_keys = ['name', 'version']
                    sw_type, sw_diff = incremental.get_diff('SOFTWARE', data['softwares'], sw_keys)
                    if sw_type != "NONE":
                        comm.report_event(event_type='SOFTWARE', event_data={'items': sw_diff, 'reportType': sw_type}, priority='LOW')
                    if baseline_reporter:
                        baseline_reporter.offer('SOFTWARE', data['softwares'])
                if 'usb_devices' in data and data['usb_devices']:
                    usb_keys = ['deviceId']
                    usb_type, usb_diff = incremental.get_diff('USB', data['usb_devices'], usb_keys)
                    if usb_type != "NONE":
                        comm.report_event(event_type='USB', event_data={'items': usb_diff, 'reportType': usb_type}, priority='LOW')
                    if baseline_reporter:
                        baseline_reporter.offer('USB', data['usb_devices'])
                if 'logins' in data and data['logins']:
                    login_keys = ['userName', 'loginTime']
                    login_type, login_diff = incremental.get_diff('LOGIN', data['logins'], login_keys)
                    if login_type != "NONE":
                        comm.report_event(event_type='LOGIN', event_data={'items': login_diff, 'reportType': login_type}, priority='LOW')
                    if baseline_reporter:
                        baseline_reporter.offer('LOGIN', data['logins'])
            elif name == 'TRAFFIC':
                if 'connections' in data and data['connections']:
                    comm.report_event(event_type='TRAFFIC', event_data={'items': data['connections'], 'reportType': 'FULL'}, priority='LOW')
                if 'dns' in data and data['dns']:
                    comm.report_event(event_type='DNS', event_data={'items': data['dns'], 'reportType': 'FULL'}, priority='LOW')
                _record_collector_health(name, data)
            else:
                _record_collector_health(name, data)
                # 不支持增量的直接全量
                comm.report_event(
                    event_type=name,
                    event_data={'items': data, 'reportType': 'FULL'},
                    priority='LOW'
                )
        except Exception as e:
            collector_health.record(name, 'failed', 0, str(e))
            logger.error(f"采集异常[{name}]: {e}")


def poll_and_execute_commands():
    """轮询并执行后端下发的处置指令"""
    # 常驻线程，两轮之间只隔 command_interval（默认 10s），沿用全局阈值即可
    if watchdog: watchdog.heartbeat("CommandHandler", get_int('agent.command_interval', minimum=5))
    try:
        commands = comm.get_pending_commands()
        for cmd in commands:
            cmd_id = cmd.get("id")
            cmd_type = cmd.get("commandType")
            try:
                data = json.loads(cmd.get("commandData", "{}"))
            except Exception:
                data = {}

            logger.info(f"开启执行指令: {cmd_type} {data}")

            success = False
            error_msg = None

            try:
                if cmd_type == "TERMINATE_PROCESS" or cmd_type == "TERMINATE":
                    pid = int(data.get("pid", 0))
                    if pid > 0 and psutil.pid_exists(pid):
                        p = psutil.Process(pid)
                        p.terminate()
                        success = True
                    else:
                        error_msg = f"PID {pid} 不存在"
                elif cmd_type == "DELETE_FILE":
                    path = data.get("filePath")
                    if path and os.path.exists(path):
                        os.remove(path)
                        success = True
                    else:
                        error_msg = f"文件 {path} 不存在"
                elif cmd_type == "INTRUSION_SCAN":
                    # 手动触发深度取证扫描
                    if forensic_collector:
                        scan_res = forensic_collector.collect()
                        comm.report_event(event_type="INTRUSION_REPORT", event_data=scan_res, priority="HIGH")
                        success = True
                    else:
                        error_msg = "ForensicCollector 未初始化"
                else:
                    error_msg = f"不支持的指令类型: {cmd_type}"
            except Exception as e:
                error_msg = str(e)

            if success:
                comm.update_command_status(cmd_id, "EXECUTED")
                logger.info(f"指令执行成功: {cmd_id}")
            else:
                comm.update_command_status(cmd_id, "FAILED", error_msg)
                logger.error(f"指令执行失败: {cmd_id}, 错误: {error_msg}")

    except Exception as e:
        logger.error(f"执行器状态异常: {e}")


def send_heartbeat():
    """增强版心跳 - 补全资产识别字段，并携带能力与采集健康状态"""
    mem = psutil.virtual_memory()
    # 主网卡 IP/MAC：交给 netinfo.primary_network() 判定。
    # 原先是就地枚举 + 无 break，最后一块网卡胜出，会把 VMware/Hyper-V 虚拟
    # 网卡（或拿不到 DHCP 的 APIPA 地址）当成主网卡上报。详见该模块 docstring。
    ip_addr, mac_addr = primary_network()

    caps = detect_capabilities()
    collector_health.set_capabilities(caps)
    data = {
        'hostname': platform.node(),
        'osType': detect_os_type(),
        'osVersion': detect_os_version(),
        'osPrettyName': detect_os_pretty_name(),
        'kernel': platform.release(),
        'cpuArch': detect_cpu_arch(),
        'memoryTotal': mem.total,
        'ipAddress': ip_addr,
        'macAddress': mac_addr,
        'agentVersion': AGENT_VERSION,
        # 能力与各采集器最近状态：让现场区分"系统不支持/采集失败/确实没有"
        'capabilities': caps,
        'collectorStatus': collector_health.snapshot(),
    }
    if watchdog:
        data['watchdog'] = watchdog.health()
    ok = bool(comm.heartbeat(data))
    if ok and upgrade_mgr is not None:
        try:
            upgrade_mgr.confirm_after_heartbeat()
        except Exception as e:
            logger.warning(f"升级确认异常: {e}")
    return ok


def _popup_error(msg):
    """collect-user 模式隐藏了控制台，错误必须用弹窗告诉用户"""
    try:
        import tkinter
        from tkinter import messagebox
        root = tkinter.Tk()
        root.withdraw()
        messagebox.showerror('XDR 终端登记', msg, parent=root)
        root.destroy()
    except Exception:
        print('[-] ' + msg, file=sys.stderr)


def run_doctor():
    """--doctor：输出 JSON 自检，不启动采集、不发网络请求"""
    report = {
        'agentVersion': AGENT_VERSION,
        'basePath': get_base_path(),
        'os': {
            'osType': detect_os_type(),
            'osVersion': detect_os_version(),
            'osPrettyName': detect_os_pretty_name(),
            'kernel': platform.release(),
            'arch': detect_cpu_arch(),
            'win7': DETECT_CAPS.get('win7'),
        },
        'capabilities': detect_capabilities(),
        'collectorStatus': collector_health.snapshot(),
        'configWarnings': [],
        'cache': {},
        'tokenPresent': False,
    }
    try:
        load_config()
        report['configWarnings'] = validate_config()
        # 输出实际生效的 server_url：内网现场没有 Python，只能手工改 config.yaml，
        # 改完有没有生效全靠这个字段判断。没有它时，改错了地址只会表现为
        # 「装上了但平台看不到」，现场无法区分是地址问题、网络问题还是密钥问题。
        try:
            report['serverUrl'] = get_server_url()
        except Exception as e:
            report['serverUrl'] = f'(无效: {e})'
    except Exception as e:
        report['configWarnings'] = [f'配置加载失败: {e}']
    try:
        cache_db = os.path.join(get_base_path(), 'cache.db')
        if os.path.exists(cache_db):
            report['cache']['sizeBytes'] = os.path.getsize(cache_db)
            import sqlite3
            conn = sqlite3.connect(cache_db, timeout=1)
            try:
                report['cache']['events'] = conn.execute('SELECT COUNT(*) FROM event_cache').fetchone()[0]
            finally:
                conn.close()
        report['tokenPresent'] = bool(
            os.path.exists(os.path.join(get_base_path(), '.agent_token')))
    except Exception as e:
        report['cache']['error'] = str(e)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


def run_collect_user():
    """单独运行一次「终端登记」窗口（--collect-user）。

    服务化后主进程以 SYSTEM 身份运行在会话 0，tkinter 界面弹不到用户桌面，
    因此登记改由用户双击桌面快捷方式触发：本模式只读 config.yaml 与已注册令牌，
    弹窗、上报，然后退出，不启动采集、心跳、看门狗等任何后台线程。
    """
    # 隐藏自带的控制台窗口，只留登记界面
    if sys.platform == 'win32':
        try:
            import ctypes
            from ctypes import wintypes
            user32 = ctypes.WinDLL('user32', use_last_error=True)
            user32.GetConsoleWindow.argtypes = []
            user32.GetConsoleWindow.restype = wintypes.HWND
            user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
            user32.ShowWindow.restype = wintypes.BOOL
            hwnd = user32.GetConsoleWindow()
            if hwnd:
                user32.ShowWindow(hwnd, 0)
        except Exception:
            pass

    try:
        load_config()
    except Exception as e:
        _popup_error('配置文件加载失败，请确认 config.yaml 与程序在同一目录。\n\n%s' % e)
        return 2

    from agent.comm.comm_manager import CommManager
    agent_id = get_agent_id()
    if not agent_id:
        _popup_error('本终端尚未完成注册。\n\n请先运行 install-service.bat 安装服务，'
                     '等待 1 分钟后（Agent 会自动注册）再打开本窗口。')
        return 3

    try:
        comm_local = CommManager()
    except Exception as e:
        _popup_error('初始化通信失败。\n\n%s' % e)
        return 4

    # 优先走 UserInfoManager：先加密落本地库再上报，断网也不会白填一次
    try:
        from agent.user_info.manager import UserInfoManager
        manager = UserInfoManager(comm_local)

        def on_submit(data):
            manager.save_and_report(data, block=True)
    except Exception as e:
        # 目录不可写时降级为直接上报（不落库）
        logging.getLogger('xdr-agent').warning(f'本地存储不可用，改为直接上报: {e}')

        def on_submit(data):
            comm_local.post(f'/api/v1/assets/{agent_id}/asset-user', data, compress=False)

    from agent.user_info.collector_gui import UserInfoCollectorGUI
    UserInfoCollectorGUI(on_submit).run()
    return 0


def _schedule_job(scheduler, func, seconds, job_id, first_delay=None):
    """统一任务参数：合并补跑、禁止同任务并发、错峰容忍，避免休眠/时钟跳变后堆积"""
    kwargs = dict(
        seconds=seconds,
        id=job_id,
        coalesce=True,
        max_instances=1,
        misfire_grace_time=max(30, min(int(seconds), 300)),
    )
    if first_delay is not None:
        kwargs['next_run_time'] = datetime.now() + timedelta(seconds=first_delay)
    scheduler.add_job(func, 'interval', **kwargs)


def main():
    global logger, comm, collectors, incremental, traffic_collector, matcher, forensic_collector, watchdog, baseline_reporter
    global policy_sync, compliance_checker, _scheduler, upgrade_mgr

    # 版本查询：供升级预检与运维排查（不初始化日志、不联网）
    if '--version' in sys.argv:
        print(f"xdr-agent-win {AGENT_VERSION}")
        sys.exit(0)
    # 启动凭证：升级替换脚本据此判断"新进程真的跑起来了"。
    # 不能用 tasklist 按镜像名判断——同机其他目录的同名探针会命中，导致静默假成功。
    # 注意位置：必须放在单实例锁之后写，否则"因已有实例而立即退出"也会留下凭证，
    # 把一次失败的重启伪装成成功。
    _boot_marker = _extract_arg(sys.argv, '--boot-marker')
    # 终端登记模式：独立进程，只弹窗上报，不进入常驻采集流程
    if '--collect-user' in sys.argv:
        sys.exit(run_collect_user())
    if '--doctor' in sys.argv:
        sys.exit(run_doctor())

    try:
        base_dir = get_base_path()

        try:
            load_config()
        except Exception as e:
            # 此时 logger 可能还没初始化，直接打到 stderr
            print(f"[-] 核心配置加载失败，请确保 config.yaml 存在于程序同级目录: {e}", file=sys.stderr)
            sys.exit(1)

        logger = setup_logger()
        logger.info("=" * 50)
        logger.info("XDR Agent Phase 2 启动中...")

        # 单实例检查必须在任何后台线程/数据库初始化之前
        if not _acquire_single_instance():
            logger.warning("已有 Agent 实例在运行（单实例互斥量已存在），本进程退出，"
                           "避免重复采集与 cache.db 争用")
            sys.exit(0)
        if _instance_error:
            logger.warning(f"单实例锁创建异常（降级继续启动）: {_instance_error}")

        # 拿到单实例锁才算真正启动成功：此刻写升级启动凭证
        if _boot_marker:
            try:
                with open(_boot_marker, 'w', encoding='utf-8') as f:
                    f.write(f"{AGENT_VERSION}|{os.getpid()}|{time.strftime('%Y-%m-%d %H:%M:%S')}\n")
            except OSError as e:
                logger.warning(f"写升级启动凭证失败: {e}")

        # 配置自检：server_url 非法直接退出，其余问题只告警
        try:
            for warn in validate_config():
                logger.warning(f"配置检查: {warn}")
        except ValueError as e:
            logger.error(f"配置错误，无法启动: {e}")
            print(f"[-] 配置错误: {e}", file=sys.stderr)
            sys.exit(1)

        # 信号处理：SIGTERM/SIGINT/SIGBREAK 走统一优雅退出
        _install_signal_handlers()

        # 启动自保护看门狗
        config_path = os.path.join(base_dir, "config.yaml")
        # 僵死阈值取 1.5 倍采集周期（至少 180s），否则采集间隔内必然误判"僵死"
        collect_sec = get_int('collector.asset_interval', minimum=10)
        watchdog = AgentWatchdog(config_path, stale_after=max(180, int(collect_sec * 1.5)))
        watchdog.on_fatal = _request_shutdown
        watchdog.start()

        # ====== 初始化通信（先于注册，用于换取 Agent JWT）======
        comm = CommManager()
        incremental = IncrementalManager()
        upgrade_mgr = UpgradeManager(comm, on_restart=_request_shutdown)

        # ====== 重注册 / 换取凭证 ======
        cfg = get_config()
        need_register = cfg['agent'].get('re_register', False) or not get_agent_id()

        if need_register:
            logger.info("检测到重注册标志或缺少 AgentID，开始执行全新注册流程...")

            # 1. 清除旧缓存
            import sqlite3
            cache_db = os.path.join(base_dir, 'cache.db')
            if os.path.exists(cache_db):
                try:
                    conn = sqlite3.connect(cache_db)
                    conn.execute("DELETE FROM user_info WHERE 1=1")
                    conn.execute("DELETE FROM event_cache WHERE 1=1")
                    conn.commit()
                    conn.close()
                    logger.info("已清除本地缓存数据")
                except Exception as e:
                    logger.warning(f"清除缓存时出错(可忽略): {e}")

            incremental_state_file = os.path.join(base_dir, 'cache', 'incremental_state.json')
            if os.path.exists(incremental_state_file):
                try:
                    os.remove(incremental_state_file)
                    logger.info("已清除增量状态缓存")
                except Exception as e:
                    pass

            # 2. 生成新 AgentID 并向后端注册换取 JWT
            import uuid
            new_agent_id = f"AGENT-{uuid.uuid4().hex[:16].upper()}"
            logger.info(f"生成新 AgentID: {new_agent_id}")

            set_agent_id(new_agent_id)
            if not comm.register_agent(new_agent_id):
                logger.warning("首次注册未成功，将在请求返回 401 时自动重试")

            # 3. 回写 re_register = false
            cfg['agent']['re_register'] = False
            save_config()
            if watchdog: watchdog.update_baseline()
            logger.info("re_register 标志已自动回写为 false")
        elif not comm.has_token():
            # 老版本升级场景：沿用已有 agentId，只换取凭证，不重置资产身份
            logger.info("本地缺少 Agent 凭证，尝试注册换取 Token...")
            if not comm.register_agent():
                logger.warning("凭证获取失败，将在请求返回 401 时自动重试")
            if watchdog: watchdog.update_baseline()

        # 升级收尾：读取上次升级留下的标记（确认新版本或上报回滚失败）
        try:
            upgrade_mgr.on_startup()
        except Exception as e:
            logger.warning(f"升级启动检查异常: {e}")

        # 4. 用户信息采集：本地无记录时弹窗；有记录则启动时补报一次
        try:
            from agent.user_info.manager import UserInfoManager
            user_mgr = UserInfoManager(comm)
            user_mgr.check_and_collect()
        except Exception as e:
            logger.error(f"用户信息采集窗口弹出失败 (可能是无界面环境): {e}")

        # 规则引擎 (可选加载)
        rules_path = os.path.join(base_dir, "agent/rules/attack_features.yaml")
        if getattr(sys, 'frozen', False):
            rules_path = os.path.join(sys._MEIPASS, "agent/rules/attack_features.yaml")

        if os.path.exists(rules_path):
            matcher = SignatureMatcher(rules_path)
        else:
            logger.warning(f"检测到规则文件缺失: {rules_path}, 特征匹配引擎将跳过。")
            matcher = SignatureMatcher(None)

        # 策略同步与合规检查：必须在检测器创建之前实例化，否则 bind 到的是 None
        policy_sync = PolicySync(comm)
        compliance_checker = ComplianceChecker(comm)
        if policy_sync.enabled or compliance_checker.enabled:
            logger.info(
                f"策略同步: {'开' if policy_sync.enabled else '关'} (每 {policy_sync.interval}s) / "
                f"合规检查: {'开' if compliance_checker.enabled else '关'} (每 {compliance_checker.interval}s)"
            )

        # 1. 启动实时检测模块 (线程驱动)
        logger.info("启动实时检测模块...")
        logger.info(f"运行环境能力: {capability_summary()}")
        collector_health.set_capabilities(DETECT_CAPS)

        # 指令监控
        cmd_monitor = CommandMonitor(report_alert)
        cmd_monitor.start()
        _stoppables.append(cmd_monitor)

        # 勒索监控
        ransom_detector = RansomwareDetector(report_alert)
        ransom_detector.start()
        _stoppables.append(ransom_detector)

        # USB 存储管控：策略到位后按 usb.enabled / mode 写注册表，并监控可移动盘接入
        usb_control = UsbControl(report_alert)
        usb_control.start()
        _stoppables.append(usb_control)

        # 检测器就绪后再绑定策略，避免策略在实例创建前到达而丢失
        if policy_sync:
            policy_sync.bind(command_monitor=cmd_monitor, ransomware=ransom_detector,
                             usb_control=usb_control)
            try:
                policy_sync.sync(force=True)
            except Exception as e:
                logger.warning(f"首次拉取策略失败，将在下个周期重试: {e}")

        # 4104 PowerShell 挂钩与注册表事件监控 (A 队列强化)
        # Win7 出厂是 PowerShell 2.0，没有脚本块日志（4104），硬订阅只会拿到空流
        if DETECT_CAPS.get('scriptBlockLog'):
            event_detector = EventDetector(report_alert)
            event_detector.start()
            _stoppables.append(event_detector)
        else:
            logger.warning("当前系统不支持 PowerShell 4104 脚本块日志（需 Win8+/PS 5.0），该检测不启用")

        # 2. 启动流量监听 (混杂模式)
        if DETECT_CAPS.get('traffic'):
            logger.info("开启网卡混杂模式流量监听...")
            traffic_collector = TrafficCollector()
            traffic_collector.start_sniffing()
            _stoppables.append(traffic_collector)
        else:
            logger.warning("流量监听不可用（scapy 或 Npcap 缺失），跳过；资产与告警上报不受影响")

        # 3. 初始化周期采集器（None 不能入列：原实现每轮都会抛 NoneType.name 错误）
        proc_coll = ProcessCollector()
        port_coll = PortCollector()
        forensic_collector = ForensicCollector(proc_coll, port_coll)

        collectors = [c for c in [
            proc_coll,
            HostCollector(),
            port_coll,
            ExtraCollector(),
            traffic_collector,
        ] if c is not None]

        # 基线快照上报器：只在服务端存在 ACTIVE 基线时才真正上报
        baseline_reporter = BaselineReporter(comm)
        baseline_reporter.refresh(force=True)
        if baseline_reporter.active_types():
            logger.info(f"已加载生效基线类型: {baseline_reporter.active_types()}")

        # 4. 立即执行首次数据上报与心跳
        logger.info("执行首次心跳与资产上报...")
        try:
            send_heartbeat()
            collect_and_report()
        except Exception as e:
            logger.error(f"首次上报失败: {e}")

        # 5. 启动定时任务（周期统一来自 config.yaml，缺省值见 agent/core/config.py 的 DEFAULTS）
        collect_interval = get_int('collector.asset_interval', minimum=10)
        heartbeat_interval = get_int('heartbeat.interval', minimum=10)
        command_interval = get_int('agent.command_interval', minimum=5)
        flush_interval = get_int('comm.flush_interval', minimum=10)
        forensic_interval = get_int('collector.forensic_interval', minimum=300)

        logger.info(
            f"调度周期: 采集 {collect_interval}s / 心跳 {heartbeat_interval}s / "
            f"指令 {command_interval}s / 补传 {flush_interval}s / 取证 {forensic_interval}s"
        )

        scheduler = BlockingScheduler()
        _scheduler = scheduler
        _schedule_job(scheduler, collect_and_report, collect_interval, 'collect')
        _schedule_job(scheduler, send_heartbeat, heartbeat_interval, 'heartbeat')
        _schedule_job(scheduler, poll_and_execute_commands, command_interval, 'commands')
        _schedule_job(scheduler, comm.flush_cache, flush_interval, 'flush_cache')

        # 深度取证定期执行
        def periodic_forensic():
            if forensic_collector:
                if watchdog:
                    # 必须带 forensic_interval（默认 3600s）。此模块是批处理任务：
                    # 两轮之间 3600 秒内没有任何东西活着，用常驻线程的 450s 阈值衡量
                    # 会让它在每轮取证结束后约 8 分钟被判"僵死"并杀掉整个探针。
                    watchdog.heartbeat("Forensic", forensic_interval)
                res = forensic_collector.collect()
                comm.report_event(event_type="INTRUSION_REPORT", event_data=res, priority="LOW")

        _schedule_job(scheduler, periodic_forensic, forensic_interval, 'forensic_periodic')

        # 策略同步：服务端版本号变化时才真正应用
        if policy_sync and policy_sync.enabled:
            _schedule_job(scheduler, policy_sync.sync, policy_sync.interval, 'policy_sync')

        # 合规检查：默认 6 小时一次，首次启动延迟 60 秒执行，避免和采集抢资源
        if compliance_checker and compliance_checker.enabled:
            _schedule_job(scheduler, compliance_checker.run, compliance_checker.interval,
                          'compliance', first_delay=60)

        logger.info("XDR Agent Phase 2 运行中...")
        # 远程升级轮询：拉取待办任务 → 下载校验 → 替换重启
        if upgrade_mgr.enabled:
            _schedule_job(scheduler, upgrade_mgr.poll, upgrade_mgr.poll_interval,
                          'upgrade_poll', first_delay=15)
        scheduler.start()
        if _shutdown_reason:
            logger.warning(f"调度器已退出: {_shutdown_reason}")

    except (KeyboardInterrupt, SystemExit):
        if logger:
            logger.info("正在停止 Agent...")
    except Exception:
        import traceback
        error_info = traceback.format_exc()
        if logger:
            logger.critical(f"FATAL: Agent 崩溃退出! 详情:\n{error_info}")
        else:
            print(f"FATAL: Agent 崩溃退出! 详情:\n{error_info}", file=sys.stderr)
        _cleanup()
        os._exit(1)
    finally:
        _cleanup()


if __name__ == '__main__':
    main()
