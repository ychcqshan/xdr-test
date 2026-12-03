"""
A-COMP-001: 终端合规检查与上报

设计取舍：
- 只做能从本机读到实据的检查项，读不到的判 WARNING 而不是 FAIL，避免误伤。
- 检查项 key 与服务端 compliance_standard.content 里的 key 一一对应，
  前端按 key 显示中文名，Agent 不需要关心展示。
- 整体结论：有 FAIL 即 FAIL，只有 WARNING 则 WARNING，全部通过才是 PASS。
"""
import json
import logging
import platform
import subprocess

from agent.core.config import get_agent_id, get_bool, get_int, get_value
from agent.core.procutil import run_text

logger = logging.getLogger('xdr-agent')


class ComplianceChecker:
    def __init__(self, comm):
        self.comm = comm
        self.enabled = get_bool('compliance.enabled')
        self.interval = get_int('compliance.interval', minimum=600)
        self._standard_id = None

        if not self.enabled:
            logger.info("合规检查已关闭 (compliance.enabled=false)")

    # ---------------- 主流程 ----------------
    def run(self) -> None:
        if not self.enabled:
            return

        agent_id = get_agent_id()
        if not agent_id:
            return

        # standardId 留空时由服务端绑定默认标准：
        # GET /compliance/standards 是用户态接口，Agent 令牌访问会被网关拒绝
        standard_id = get_value('compliance.standard_id') or ''

        items = []
        if platform.system() == 'Windows':
            items.extend([
                self._check_password_complexity(),
                self._check_lockout_threshold(),
                self._check_process_audit(),
                self._check_autorun_count(),
            ])
        else:
            items.extend([
                self._check_pwquality(),
                self._check_auditd(),
            ])

        status, score = self._summarize(items)

        payload = {
            'agentId': agent_id,
            'standardId': standard_id,
            'status': status,
            'score': score,
            'details': json.dumps(items, ensure_ascii=False),
        }
        self.comm.post_json('/api/v1/compliance/results', payload)
        logger.info(f"合规检查已上报: {status} 得分 {score} 项数 {len(items)}")

    # ---------------- Windows 检查项 ----------------
    def _net_accounts(self) -> str:
        try:
            return run_text(['net', 'accounts'], timeout=15)
        except Exception as e:
            logger.debug(f"net accounts 执行失败: {e}")
            return ''

    def _check_password_complexity(self) -> dict:
        text = self._net_accounts()
        if not text:
            return self._item('PASSWORD_COMPLEXITY', '口令复杂度策略', 'WARNING', '无法读取本地账户策略')
        # 中文系统：密码复杂性要求 / 英文：Password complexity
        passed = ('密码复杂性' in text and '启用' in text) or \
                 ('password complexity' in text.lower() and 'enabled' in text.lower())
        disabled = ('密码复杂性' in text and '禁用' in text) or \
                   ('password complexity' in text.lower() and 'disabled' in text.lower())
        if disabled:
            return self._item('PASSWORD_COMPLEXITY', '口令复杂度策略', 'FAIL', '本地未启用密码复杂性要求')
        return self._item('PASSWORD_COMPLEXITY', '口令复杂度策略',
                          'PASS' if passed else 'WARNING', '已启用密码复杂性要求' if passed else '未能确认该策略')

    def _check_lockout_threshold(self) -> dict:
        text = self._net_accounts()
        if not text:
            return self._item('LOCKOUT_THRESHOLD', '登录失败锁定', 'WARNING', '无法读取本地账户策略')
        # 中文：锁定阈值（次数） 英文：Lockout threshold
        value = self._extract_number(text, ['锁定阈值', 'Lockout threshold'])
        if value is None:
            return self._item('LOCKOUT_THRESHOLD', '登录失败锁定', 'WARNING', '未能解析锁定阈值')
        if value == 0:
            return self._item('LOCKOUT_THRESHOLD', '登录失败锁定', 'FAIL', '未设置登录失败锁定')
        return self._item('LOCKOUT_THRESHOLD', '登录失败锁定',
                          'PASS' if value <= 5 else 'WARNING', f'锁定阈值为 {value} 次')

    def _check_process_audit(self) -> dict:
        try:
            text = run_text(['auditpol', '/get', '/subcategory:进程创建'], timeout=15)
        except subprocess.CalledProcessError:
            try:
                text = run_text(['auditpol', '/get', '/subcategory:Process Creation'], timeout=15)
            except Exception:
                text = ''
        except Exception:
            text = ''
        if not text:
            return self._item('AUDIT_PROCESS', '审核进程创建', 'WARNING', '无法查询审计策略')
        if '成功' in text or 'Success' in text:
            return self._item('AUDIT_PROCESS', '审核进程创建', 'PASS', '已开启进程创建审核')
        return self._item('AUDIT_PROCESS', '审核进程创建', 'FAIL', '未开启进程创建审核（4688 不可用）')

    def _check_autorun_count(self) -> dict:
        keys = [
            r'HKLM\Software\Microsoft\Windows\CurrentVersion\Run',
            r'HKCU\Software\Microsoft\Windows\CurrentVersion\Run',
        ]
        total = 0
        for key in keys:
            try:
                text = run_text(['reg', 'query', key], timeout=10)
                total += len([ln for ln in text.splitlines() if 'REG_' in ln])
            except Exception:
                continue
        if total == 0:
            return self._item('AUTORUN_REVIEW', '自启动项可控', 'PASS', '未发现自启动项')
        if total > 20:
            return self._item('AUTORUN_REVIEW', '自启动项可控', 'WARNING', f'自启动项偏多（{total} 项），建议人工核查')
        return self._item('AUTORUN_REVIEW', '自启动项可控', 'PASS', f'自启动项 {total} 项')

    # ---------------- Linux 检查项 ----------------
    def _check_pwquality(self) -> dict:
        try:
            with open('/etc/security/pwquality.conf', 'r', encoding='utf-8', errors='replace') as f:
                text = f.read()
        except Exception:
            return self._item('PASSWORD_COMPLEXITY', '口令复杂度策略', 'WARNING', '未找到 pwquality.conf')
        has_minlen = 'minlen' in text and not text.strip().startswith('#')
        return self._item('PASSWORD_COMPLEXITY', '口令复杂度策略',
                          'PASS' if 'minlen' in text else 'FAIL',
                          '已配置最小长度' if has_minlen else '未配置口令最小长度')

    def _check_auditd(self) -> dict:
        try:
            text = run_text(['systemctl', 'is-active', 'auditd'], timeout=10).strip()
        except Exception:
            return self._item('AUDIT_PROCESS', '审核进程创建', 'WARNING', '无法查询 auditd 状态')
        return self._item('AUDIT_PROCESS', '审核进程创建',
                          'PASS' if text == 'active' else 'FAIL', f'auditd 状态: {text}')

    # ---------------- 工具 ----------------
    def _extract_number(self, text: str, labels: list):
        for line in text.splitlines():
            for label in labels:
                if label in line:
                    digits = ''.join(ch for ch in line if ch.isdigit())
                    if digits:
                        return int(digits)
        return None

    def _item(self, key: str, name: str, status: str, message: str) -> dict:
        return {'key': key, 'name': name, 'status': status, 'message': message}

    def _summarize(self, items: list):
        failed = [i for i in items if i['status'] == 'FAIL']
        warned = [i for i in items if i['status'] == 'WARNING']
        if failed:
            status = 'FAIL'
        elif warned:
            status = 'WARNING'
        else:
            status = 'PASS'
        passed = len([i for i in items if i['status'] == 'PASS'])
        score = int(round(passed * 100 / len(items))) if items else 0
        return status, score
