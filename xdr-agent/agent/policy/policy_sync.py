"""
A-POL-001: 服务端策略下发与运行期应用

职责边界：
- 优先级（AGENT > GROUP > GLOBAL）由 policy-service 计算，Agent 只拉 /policies/effective 拿最终结果。
- 这里只解析 content JSON 并应用到已实例化的检测器，不重新计算策略合并。
- 拉取失败时保留上一次生效的配置，不清空，避免网络抖动把防护全关掉。
"""
import json
import logging

from agent.core.config import get_agent_id, get_bool, get_int

logger = logging.getLogger('xdr-agent')

LEVEL_ORDER = ('LOW', 'MEDIUM', 'HIGH', 'CRITICAL')


class PolicySync:
    """定时拉取生效策略并应用到检测器"""

    def __init__(self, comm):
        self.comm = comm
        self.enabled = get_bool('policy.enabled')
        self.interval = get_int('policy.sync_interval', minimum=60)

        self._command_monitor = None
        self._ransomware = None
        self._usb_control = None
        self._last_version = None

        if not self.enabled:
            logger.info("策略同步已关闭 (policy.enabled=false)")

    def bind(self, command_monitor=None, ransomware=None, usb_control=None):
        """绑定检测器实例，策略到达后直接改运行参数"""
        self._command_monitor = command_monitor
        self._ransomware = ransomware
        self._usb_control = usb_control

    def sync(self, force: bool = False) -> None:
        if not self.enabled:
            return

        agent_id = get_agent_id()
        if not agent_id:
            return

        resp = self.comm.get(f'/api/v1/policies/effective/{agent_id}')
        if not resp or resp.get('code') != 200:
            return

        policy = resp.get('data')
        if not policy:
            return

        version = policy.get('version')
        if not force and version is not None and version == self._last_version:
            return

        try:
            content = json.loads(policy.get('content') or '{}')
        except (TypeError, ValueError):
            logger.warning("策略内容不是合法 JSON，本次跳过")
            return

        self._apply(content)
        self._last_version = version
        logger.info(f"已应用服务端策略: {policy.get('name')} v{version}")

    def _apply(self, content: dict) -> None:
        # 1. 命令检测等级
        command = content.get('commands') or {}
        min_level = str(command.get('minLevel') or '').upper()
        if min_level in LEVEL_ORDER and self._command_monitor is not None:
            self._command_monitor.min_level = min_level

        # 2. 告警推送等级（低于该等级只记本地日志）
        alert = content.get('alert') or {}
        alert_level = str(alert.get('minLevel') or '').upper()
        if alert_level in LEVEL_ORDER:
            try:
                from agent.core import config as cfg
                cfg.get_config().setdefault('detector', {}).setdefault('alert', {})[
                    'min_level'] = alert_level
            except Exception:
                pass

        # 3. 勒索防护开关
        ransomware = content.get('ransomware') or {}
        if 'enabled' in ransomware and self._ransomware is not None:
            self._ransomware.enabled = bool(ransomware.get('enabled'))
            if ransomware.get('enabled') and not getattr(self._ransomware, '_deployed', False):
                try:
                    self._ransomware.deploy()
                except Exception as e:
                    logger.warning(f"按策略投放诱饵文件失败: {e}")

        # 4. 命令规则（策略页配的 rules，action=BLOCK 命中即终止进程）
        rules = command.get('rules') or []
        if rules and self._command_monitor is not None:
            try:
                self._command_monitor.set_policy_rules(rules)
            except Exception as e:
                logger.warning(f"应用策略命令规则失败: {e}")

        # 5. USB 管控（enabled / mode / scope）
        usb = content.get('usb') or {}
        if 'enabled' in usb and self._usb_control is not None:
            try:
                self._usb_control.apply(bool(usb.get('enabled')),
                                        usb.get('mode') or 'READ_ONLY',
                                        usb.get('scope'))
            except Exception as e:
                logger.warning(f"应用 USB 管控策略失败: {e}")
