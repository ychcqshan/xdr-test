"""
A-BL-001~007: 基线快照上报

设计要点：
- 比对放在服务端（baseline-service）执行，比对键只有一处定义，避免 Agent 与服务端
  各写一套规则导致「永久全量偏差」。
- Agent 只负责把采集结果按统一字段归一化后上报；服务端没有生效基线时返回 NO_BASELINE，
  这里直接跳过，不产生噪音日志。
- 同一份快照在 min_report_interval 内不重复上报，降低带宽与服务端压力。
"""
import hashlib
import json
import logging
import threading
import time
from typing import Any, Dict, List, Optional

from agent.core.config import get_agent_id, get_int, get_bool

logger = logging.getLogger('xdr-agent')

# 与服务端 BaselineService.buildItemKey 保持一致的字段命名
SUPPORTED_TYPES = ('PROCESS', 'PORT', 'USB', 'LOGIN', 'SOFTWARE')


class BaselineReporter:
    """按服务端生效基线上报快照"""

    def __init__(self, comm):
        self.comm = comm
        # get_bool/get_int 的兜底值来自 DEFAULTS，不接受 default 参数
        self.enabled = get_bool('baseline.enabled')
        self.refresh_interval = get_int('baseline.refresh_interval', minimum=60)
        self.min_report_interval = get_int('baseline.min_report_interval', minimum=30)

        self._active_types: Dict[str, Any] = {}
        self._last_refresh = 0.0
        self._last_report: Dict[str, tuple] = {}
        self._lock = threading.Lock()

        if not self.enabled:
            logger.info("基线快照上报已关闭 (baseline.enabled=false)")

    # ---------------- 基线元数据 ----------------
    def refresh(self, force: bool = False) -> None:
        """拉取当前生效的基线类型；失败时保留上一次结果"""
        now = time.time()
        if not force and now - self._last_refresh < self.refresh_interval:
            return

        agent_id = get_agent_id()
        if not agent_id:
            return

        resp = self.comm.get(f'/api/v1/baselines/active/{agent_id}')
        self._last_refresh = now
        if not resp or resp.get('code') != 200:
            return

        data = resp.get('data') or {}
        types = data.get('types') or {}
        with self._lock:
            previous = set(self._active_types.keys())
            self._active_types = types
        added = set(types.keys()) - previous
        if added:
            logger.info(f"生效基线类型更新: {sorted(types.keys())}")
        elif previous and not types:
            logger.info("服务端已无生效基线，暂停基线快照上报")

    def active_types(self) -> List[str]:
        with self._lock:
            return list(self._active_types.keys())

    # ---------------- 快照上报 ----------------
    def offer(self, baseline_type: str, items: List[dict]) -> None:
        """采集完成后调用；内部判断是否需要上报"""
        if not self.enabled or not items:
            return
        if baseline_type not in SUPPORTED_TYPES:
            return

        self.refresh()
        with self._lock:
            if baseline_type not in self._active_types:
                return

        normalized = normalize(baseline_type, items)
        if not normalized:
            return

        digest = hashlib.md5(
            json.dumps(normalized, sort_keys=True, ensure_ascii=False).encode('utf-8')
        ).hexdigest()

        now = time.time()
        last = self._last_report.get(baseline_type)
        if last and last[0] == digest and now - last[1] < self.min_report_interval:
            return

        agent_id = get_agent_id()
        resp = self.comm.post_json(
            f'/api/v1/baselines/snapshot/{agent_id}/{baseline_type}', normalized
        )
        if not resp or resp.get('code') != 200:
            return

        self._last_report[baseline_type] = (digest, now)
        data = resp.get('data') or {}
        total = data.get('totalDiff') or 0
        if total:
            logger.warning(
                f"{baseline_type} 基线偏差: 新增{data.get('added', 0)} "
                f"缺失{data.get('removed', 0)} 修改{data.get('modified', 0)}"
                f"{'（已生成告警）' if data.get('alerted') else ''}"
            )
        else:
            logger.debug(f"{baseline_type} 基线比对无偏差")


# ---------------- 字段归一化 ----------------

def _port_of(local_addr: str) -> str:
    """从 '0.0.0.0:135' / '[::]:135' 中取端口"""
    if not local_addr:
        return ''
    text = str(local_addr)
    if ']:' in text:
        return text.rsplit(']:', 1)[-1]
    if ':' in text:
        return text.rsplit(':', 1)[-1]
    return ''


def normalize(baseline_type: str, items: List[dict]) -> List[dict]:
    """把采集器输出映射成服务端比对使用的字段名"""
    result: List[dict] = []
    seen = set()

    for item in items:
        if not isinstance(item, dict):
            continue

        if baseline_type == 'PROCESS':
            key = f"{item.get('name', '')}|{item.get('path', '')}"
            if key in seen:
                continue
            seen.add(key)
            result.append({
                'name': item.get('name', ''),
                'path': item.get('path', ''),
                'pid': item.get('pid'),
                'username': item.get('username'),
            })

        elif baseline_type == 'PORT':
            # 只关注监听端口，外部连接会随访问对象变化，纳入基线没有意义
            if str(item.get('status', '')).upper() not in ('LISTEN', 'LISTENING'):
                continue
            port = _port_of(item.get('localAddr', ''))
            if not port:
                continue
            protocol = str(item.get('protocol', '')).upper()
            key = f"{port}|{protocol}"
            if key in seen:
                continue
            seen.add(key)
            result.append({
                'port': port,
                'protocol': protocol,
                'processName': item.get('processName', ''),
                'pid': item.get('pid'),
            })

        elif baseline_type == 'USB':
            serial = item.get('serialNumber') or item.get('deviceId') or item.get('name', '')
            key = str(serial)
            if not key or key in seen:
                continue
            seen.add(key)
            result.append({
                'serialNumber': key,
                'name': item.get('name', ''),
                'status': item.get('status', ''),
                'class': item.get('class', ''),
            })

        elif baseline_type == 'LOGIN':
            username = item.get('username') or item.get('userName') or ''
            if not username:
                continue
            host = item.get('host') or 'localhost'
            login_type = item.get('loginType') or ('REMOTE' if host != 'localhost' else 'LOCAL')
            key = f"{username}|{login_type}"
            if key in seen:
                continue
            seen.add(key)
            result.append({
                'username': username,
                'loginType': login_type,
                'host': host,
                'loginTime': item.get('loginTime', ''),
            })

        elif baseline_type == 'SOFTWARE':
            name = item.get('name', '')
            if not name:
                continue
            publisher = item.get('publisher', '')
            key = f"{name}|{publisher}"
            if key in seen:
                continue
            seen.add(key)
            result.append({
                'name': name,
                'publisher': publisher,
                'version': item.get('version', ''),
                'installDate': item.get('installDate', ''),
            })

    return result
