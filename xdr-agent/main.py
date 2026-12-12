"""
XDR Agent 主入口 - Phase 2 (Advanced Detection & Enriched Collection)
"""
import os
import sys
import platform
import logging
import threading
import psutil
import socket
import subprocess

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


def _acquire_single_instance() -> bool:
    """拿单实例锁；已有实例在跑返回 False。非 Windows 降级为文件锁。"""
    global _instance_handle
    try:
        if sys.platform == 'win32':
            import ctypes
            from ctypes import wintypes

            kernel32 = ctypes.windll.kernel32
            ERROR_ALREADY_EXISTS = 183
            # Global\\ 覆盖所有会话（SYSTEM 服务 + 用户手工启动）；
            # 普通用户没有 SeCreateGlobalPrivilege 时退回本会话命名空间。
            for name in ('Global\\XDR-Agent-SingleInstance', 'Local\\XDR-Agent-SingleInstance'):
                handle = kernel32.CreateMutexW(None, wintypes.BOOL(True), name)
                if not handle:
                    continue
                if kernel32.GetLastError() == ERROR_ALREADY_EXISTS:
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
    except Exception:
        return True

from apscheduler.schedulers.blocking import BlockingScheduler
from datetime import datetime, timedelta

from agent.core.config import load_config, get_config, get_agent_id, set_agent_id, save_config, get_int, get_bool, get_value, validate_config
from agent.core.logger import setup_logger
from agent.core.platform_info import capabilities as detect_capabilities, capability_summary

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
from agent.comparator.baseline_reporter import BaselineReporter
from agent.policy.policy_sync import PolicySync
from agent.compliance.checker import ComplianceChecker

from agent.detector.ransomware import RansomwareDetector
from agent.detector.command_monitor import CommandMonitor
from agent.detector.usb_control import UsbControl
from agent.detector.signature_matcher import SignatureMatcher
from agent.detector.event_detector import EventDetector
from agent.core.watchdog import AgentWatchdog
import json

logger: logging.Logger = None
comm: CommManager = None
incremental: IncrementalManager = None
matcher: SignatureMatcher = None
baseline_reporter: BaselineReporter = None
policy_sync: PolicySync = None
compliance_checker: ComplianceChecker = None

# 实例列表
collectors = []
detectors = []
traffic_collector: TrafficCollector = None
forensic_collector: ForensicCollector = None
watchdog: AgentWatchdog = None

SEVERITY_ORDER = {'LOW': 1, 'MEDIUM': 2, 'HIGH': 3, 'CRITICAL': 4}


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
        if watchdog: watchdog.heartbeat(f"Collector_{collector.name()}")
        try:
            name = collector.name()
            data = collector.collect()
            if not data:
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
                        "status": p.get("status")
                    })
                
                report_type, diff_items = incremental.get_diff(name, items, key_fields)
                if report_type != "NONE":
                    comm.report_event(event_type=name, event_data={'items': diff_items, 'reportType': report_type}, priority='LOW')

                if baseline_reporter:
                    baseline_reporter.offer('PORT', items)

            elif name == 'EXTRA':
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
            else:
                # 不支持增量的直接全量
                comm.report_event(
                    event_type=name,
                    event_data={'items': data, 'reportType': 'FULL'},
                    priority='LOW'
                )
        except Exception as e:
            logger.error(f"采集异常: {e}")

def poll_and_execute_commands():
    """轮询并执行后端下发的处置指令"""
    if watchdog: watchdog.heartbeat("CommandHandler")
    try:
        commands = comm.get_pending_commands()
        for cmd in commands:
            cmd_id = cmd.get("id")
            cmd_type = cmd.get("commandType")
            try:
                data = json.loads(cmd.get("commandData", "{}"))
            except:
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
    """增强版心跳 - 补全资产识别字段"""
    mem = psutil.virtual_memory()
    # 获取主网卡 IP/MAC
    ip_addr = "127.0.0.1"
    mac_addr = "00:00:00:00:00:00"
    try:
        for interface, addrs in psutil.net_if_addrs().items():
            for addr in addrs:
                if addr.family == socket.AF_INET and not addr.address.startswith("127."):
                    ip_addr = addr.address
                if addr.family == psutil.AF_LINK: # MAC
                    mac_addr = addr.address
    except: pass

    data = {
        'hostname': platform.node(),
        'osType': platform.system().upper(),
        'osVersion': platform.version(),
        'cpuArch': platform.machine(),
        'memoryTotal': mem.total,
        'ipAddress': ip_addr,
        'macAddress': mac_addr,
        'agentVersion': AGENT_VERSION,
    }
    comm.heartbeat(data)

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
            hwnd = ctypes.windll.kernel32.GetConsoleWindow()
            if hwnd:
                ctypes.windll.user32.ShowWindow(hwnd, 0)
        except Exception:
            pass

    try:
        load_config()
    except Exception as e:
        _popup_error('配置文件加载失败，请确认 config.yaml 与程序在同一目录。\n\n%s' % e)
        return 2

    from agent.core.config import get_agent_id
    from agent.comm.comm_manager import CommManager
    from agent.user_info.collector_gui import UserInfoCollectorGUI

    agent_id = get_agent_id()
    if not agent_id:
        _popup_error('本终端尚未完成注册。\n\n请先运行 install-service.bat 安装服务，'
                     '等待 1 分钟后（Agent 会自动注册）再打开本窗口。')
        return 3

    try:
        comm = CommManager()
    except Exception as e:
        _popup_error('初始化通信失败。\n\n%s' % e)
        return 4

    # 优先走 UserInfoManager：先加密落本地库再上报，断网也不会白填一次
    try:
        from agent.user_info.manager import UserInfoManager
        manager = UserInfoManager(comm)

        def on_submit(data):
            manager.save_and_report(data, block=True)
    except Exception as e:
        # 目录不可写时降级为直接上报（不落库）
        logging.getLogger('xdr-agent').warning(f'本地存储不可用，改为直接上报: {e}')

        def on_submit(data):
            comm.post(f'/api/v1/assets/{agent_id}/asset-user', data, compress=False)

    UserInfoCollectorGUI(on_submit).run()
    return 0


def main():
    # 终端登记模式：独立进程，只弹窗上报，不进入常驻采集流程
    if '--collect-user' in sys.argv:
        sys.exit(run_collect_user())

    # baseline_reporter 必须在此声明：collect_and_report 读的是模块级变量，
    # 漏声明会让 main 里的赋值变成局部变量，上报器永远不会被调用（基线闭环静默失效）
    global logger, comm, collectors, incremental, traffic_collector, matcher, forensic_collector, watchdog, baseline_reporter
    global policy_sync, compliance_checker

    try:
        from agent.core.config import get_base_path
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

        # 配置自检：server_url 非法直接退出，其余问题只告警
        try:
            for warn in validate_config():
                logger.warning(f"配置检查: {warn}")
        except ValueError as e:
            logger.error(f"配置错误，无法启动: {e}")
            print(f"[-] 配置错误: {e}", file=sys.stderr)
            sys.exit(1)

        # 启动自保护看门狗
        config_path = os.path.join(base_dir, "config.yaml")
        # 僵死阈值取 1.5 倍采集周期（至少 180s），否则采集间隔内必然误判"僵死"
        collect_sec = get_int('collector.asset_interval', minimum=10)
        watchdog = AgentWatchdog(config_path, stale_after=max(180, int(collect_sec * 1.5)))
        watchdog.start()

        # ====== 初始化通信（先于注册，用于换取 Agent JWT）======
        comm = CommManager()
        incremental = IncrementalManager()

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

        # 4. 用户信息采集：本地无记录时弹窗；有记录则启动时补报一次
        #    注意：不能只在 need_register 时执行，否则已注册的终端永远不会补报，
        #    首次上报一旦失败（断网/服务端异常）该终端的单位与使用人信息就永久缺失。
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
            # 初始化一个空的匹配器或 Mock 逻辑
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
        # 能力一栏先打出来：现场排查「为什么没告警」时，先看这行就知道是不是系统不支持
        logger.info(f"运行环境能力: {capability_summary()}")
        
        # 指令监控
        cmd_monitor = CommandMonitor(report_alert)
        cmd_monitor.start()
        
        # 勒索监控
        ransom_detector = RansomwareDetector(report_alert)
        ransom_detector.start()

        # USB 存储管控：策略到位后按 usb.enabled / mode 写注册表，并监控可移动盘接入
        usb_control = UsbControl(report_alert)
        usb_control.start()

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
        else:
            logger.warning("当前系统不支持 PowerShell 4104 脚本块日志（需 Win8+/PS 5.0），该检测不启用")
        
        # 2. 启动流量监听 (混杂模式)
        if DETECT_CAPS.get('traffic'):
            logger.info("开启网卡混杂模式流量监听...")
            traffic_collector = TrafficCollector()
            traffic_collector.start_sniffing()
        else:
            logger.warning("流量监听不可用（scapy 或 Npcap 缺失），跳过；资产与告警上报不受影响")

        # 3. 初始化周期采集器
        proc_coll = ProcessCollector()
        port_coll = PortCollector()
        forensic_collector = ForensicCollector(proc_coll, port_coll)
        
        collectors = [
            proc_coll,
            HostCollector(),
            port_coll,
            ExtraCollector(),
            traffic_collector
        ]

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
        scheduler.add_job(collect_and_report, 'interval', seconds=collect_interval, id='collect')
        scheduler.add_job(send_heartbeat, 'interval', seconds=heartbeat_interval, id='heartbeat')
        scheduler.add_job(poll_and_execute_commands, 'interval', seconds=command_interval, id='commands')
        scheduler.add_job(comm.flush_cache, 'interval', seconds=flush_interval, id='flush_cache')
        
        # 深度取证定期执行
        def periodic_forensic():
            if forensic_collector:
                res = forensic_collector.collect()
                comm.report_event(event_type="INTRUSION_REPORT", event_data=res, priority="LOW")
                
        scheduler.add_job(periodic_forensic, 'interval', seconds=forensic_interval, id='forensic_periodic')

        # 策略同步：服务端版本号变化时才真正应用
        if policy_sync and policy_sync.enabled:
            scheduler.add_job(policy_sync.sync, 'interval', seconds=policy_sync.interval, id='policy_sync')

        # 合规检查：默认 6 小时一次，首次启动延迟 60 秒执行，避免和采集抢资源
        if compliance_checker and compliance_checker.enabled:
            scheduler.add_job(compliance_checker.run, 'interval',
                              seconds=compliance_checker.interval, id='compliance',
                              next_run_time=datetime.now() + timedelta(seconds=60))

        logger.info("XDR Agent Phase 2 运行中...")
        scheduler.start()

    except (KeyboardInterrupt, SystemExit):
        logger.info("正在停止 Agent...")
        if watchdog: watchdog.stop()
        if 'cmd_monitor' in locals(): cmd_monitor.stop()
        if 'ransom_detector' in locals(): ransom_detector.stop()
        if 'usb_control' in locals(): usb_control.stop()
        if 'event_detector' in locals(): event_detector.stop()
        if traffic_collector: traffic_collector.stop()
    except Exception as e:
        import traceback
        error_info = traceback.format_exc()
        if logger:
            logger.critical(f"FATAL: Agent 崩溃退出! 详情:\n{error_info}")
        else:
            print(f"FATAL: Agent 崩溃退出! 详情:\n{error_info}", file=sys.stderr)
        
        if watchdog: watchdog.stop()
        os._exit(1)

if __name__ == '__main__':
    main()
