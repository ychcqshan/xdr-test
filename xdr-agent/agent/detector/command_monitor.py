"""
命令行执行监控：Windows Security 4688 / Linux auditd EXECVE

相比早期版本的三点改进：
1. 4688 事件用 XML 解析器按字段取值，不再靠字符串切分（原实现对格式变化极脆弱）。
2. 命中规则才回调上报，未命中直接丢弃 —— 原来把系统里每一条命令行都当告警抛给后端。
3. 规则外置到 agent/rules/command_rules.yaml，支持按等级过滤与自定义扩展。
"""
import logging
import os
import platform
import re
import sys
import threading
import time
import xml.etree.ElementTree as ET
from datetime import datetime
from typing import Dict, List, Optional

import yaml

from agent.core.config import get_bool, get_value

logger = logging.getLogger('xdr-agent')

LEVEL_ORDER = {'LOW': 1, 'MEDIUM': 2, 'HIGH': 3, 'CRITICAL': 4}

# 同一命令行在窗口内只告警一次，避免脚本循环刷屏
DEDUP_WINDOW_SECONDS = 60


class CommandMonitor:
    """指令执行监控：Windows (Event 4688), Linux (Auditd)"""

    def __init__(self, alert_callback):
        self.alert_callback = alert_callback
        self._stop_event = threading.Event()

        self.enabled = get_bool('detector.command.enabled')
        min_level = str(get_value('detector.command.min_level') or 'HIGH').upper()
        self.min_level = min_level if min_level in LEVEL_ORDER else 'HIGH'

        self.rules = self._load_rules()
        self._dedup: Dict[str, float] = {}
        self._dedup_lock = threading.Lock()

        if not self.enabled:
            logger.info("命令行检测已关闭 (detector.command.enabled=false)")
        elif not self.rules:
            logger.warning("命令行检测规则为空，所有命令都不会上报")

    # ---------------- 规则 ----------------
    @staticmethod
    def _rules_path() -> str:
        if getattr(sys, 'frozen', False):
            return os.path.join(sys._MEIPASS, 'agent', 'rules', 'command_rules.yaml')
        return os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                            'rules', 'command_rules.yaml')

    def _load_rules(self) -> List[dict]:
        path = self._rules_path()
        if not os.path.exists(path):
            logger.warning(f"命令行规则文件缺失: {path}")
            return []

        try:
            with open(path, 'r', encoding='utf-8') as f:
                data = yaml.safe_load(f) or {}
        except Exception as e:
            logger.error(f"加载命令行规则失败: {e}")
            return []

        compiled = []
        for raw in data.get('rules') or []:
            rule_id = raw.get('id')
            pattern = raw.get('pattern')
            level = str(raw.get('level', 'HIGH')).upper()
            if not rule_id or not pattern or level not in LEVEL_ORDER:
                logger.warning(f"跳过非法命令行规则: {raw}")
                continue
            try:
                compiled.append({
                    'id': rule_id,
                    'name': raw.get('name', rule_id),
                    'level': level,
                    'mitre': raw.get('mitre'),
                    'regex': re.compile(pattern),
                })
            except re.error as e:
                logger.warning(f"命令行规则 {rule_id} 正则非法: {e}")

        logger.info(f"已加载 {len(compiled)} 条命令检测规则，上报等级阈值 {self.min_level}")
        return compiled

    def evaluate(self, cmd_line: str) -> Optional[dict]:
        """返回等级最高的命中规则"""
        if not cmd_line:
            return None
        best = None
        for rule in self.rules:
            try:
                if rule['regex'].search(cmd_line):
                    if best is None or LEVEL_ORDER[rule['level']] > LEVEL_ORDER[best['level']]:
                        best = rule
            except Exception:
                continue
        return best

    # ---------------- 启动 ----------------
    def start(self):
        if not self.enabled:
            return
        if platform.system() == "Windows":
            threading.Thread(target=self._monitor_windows_4688, daemon=True).start()
        else:
            threading.Thread(target=self._monitor_linux_auditd, daemon=True).start()

    # ---------------- Windows 4688 ----------------
    def _monitor_windows_4688(self):
        try:
            import win32evtlog
        except ImportError:
            logger.warning("缺少 pywin32，Windows 命令行监控不可用")
            return

        query = "*[System[EventID=4688]]"
        try:
            # 只订阅新事件，避免启动瞬间回放全部历史
            handle = win32evtlog.EvtSubscribe(
                "Security", win32evtlog.EvtSubscribeToFutureEvents, None, query)
        except Exception as e:
            logger.warning(f"订阅 4688 失败（需开启审核策略『审核进程创建』）: {e}")
            return

        logger.info("已订阅 Windows Security 4688 进程创建事件")

        while not self._stop_event.is_set():
            try:
                events = win32evtlog.EvtNext(handle, 10, 1000)
            except Exception as e:
                logger.debug(f"读取 4688 事件失败: {e}")
                time.sleep(1)
                continue

            for event in events or []:
                try:
                    xml = win32evtlog.EvtRender(event, win32evtlog.EvtRenderEventXml)
                    data = self._parse_event_xml(xml)
                    cmd_line = data.get('CommandLine') or ''
                    fields = {
                        'process': data.get('NewProcessName'),
                        'parent': data.get('ParentProcessName'),
                        'user': data.get('SubjectUserName'),
                    }
                    self._process_command('WINDOWS_4688', cmd_line, fields)
                except Exception as e:
                    logger.debug(f"解析 4688 事件失败: {e}")

    @staticmethod
    def _parse_event_xml(xml: str) -> Dict[str, str]:
        """把事件 XML 解析成 {字段名: 值}，不依赖命名空间前缀"""
        result: Dict[str, str] = {}
        if not xml:
            return result
        try:
            root = ET.fromstring(xml)
        except ET.ParseError:
            return result

        for node in root.iter():
            tag = node.tag.split('}')[-1]
            if tag != 'Data':
                continue
            name = node.get('Name')
            if name:
                result[name] = (node.text or '').strip()
        return result

    # ---------------- Linux auditd ----------------
    def _monitor_linux_auditd(self):
        audit_log = "/var/log/audit/audit.log"
        if not os.path.exists(audit_log):
            logger.warning(f"未找到 {audit_log}，Linux 命令行监控不可用")
            return

        try:
            f = open(audit_log, "r", errors="ignore")
        except Exception as e:
            logger.warning(f"打开 audit.log 失败: {e}")
            return

        logger.info("已开始跟踪 auditd EXECVE 事件")
        with f:
            f.seek(0, 2)
            while not self._stop_event.is_set():
                line = f.readline()
                if not line:
                    time.sleep(0.2)
                    continue
                if "type=EXECVE" not in line:
                    continue
                cmd_line = self._parse_execve(line)
                self._process_command('LINUX_EXECVE', cmd_line)

    @staticmethod
    def _parse_execve(line: str) -> str:
        """按 a0..aN 顺序还原命令，处理 auditd 对特殊字符的 hex 编码"""
        args: Dict[int, str] = {}
        for token in line.split():
            if len(token) > 2 and token[0] == 'a' and '=' in token:
                key, _, value = token.partition('=')
                if key[1:].isdigit():
                    args[int(key[1:])] = value.strip('"')
        if not args:
            return ''

        parts = []
        for idx in sorted(args):
            value = args[idx]
            if value.startswith('0x'):
                try:
                    value = bytes.fromhex(value[2:]).decode('utf-8', 'ignore')
                except ValueError:
                    pass
            parts.append(value)
        return ' '.join(parts)

    # ---------------- 判定与上报 ----------------
    def _is_duplicate(self, key: str) -> bool:
        now = time.time()
        with self._dedup_lock:
            last = self._dedup.get(key)
            self._dedup[key] = now
            # 清理过期键，避免长期运行后无限增长
            if len(self._dedup) > 500:
                for k, ts in list(self._dedup.items()):
                    if now - ts > DEDUP_WINDOW_SECONDS:
                        self._dedup.pop(k, None)
        return last is not None and now - last < DEDUP_WINDOW_SECONDS

    def _process_command(self, source: str, cmd_line: str, fields: dict = None):
        if not self.enabled or not cmd_line:
            return

        rule = self.evaluate(cmd_line)
        if rule is None:
            return
        if LEVEL_ORDER[rule['level']] < LEVEL_ORDER[self.min_level]:
            return
        if self._is_duplicate(f"{source}|{cmd_line}"):
            return

        alert = {
            "type": "COMMAND_EXEC",
            "source": source,
            "cmd": cmd_line[:2000],
            "severity": rule['level'],
            "rule_id": rule['id'],
            "rule_name": rule['name'],
            "mitre": rule.get('mitre'),
            "timestamp": datetime.now().isoformat(),
        }
        if fields:
            alert.update({k: v for k, v in fields.items() if v})
        self.alert_callback(alert)

    def stop(self):
        self._stop_event.set()
