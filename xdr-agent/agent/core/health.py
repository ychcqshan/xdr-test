# -*- coding: utf-8 -*-
"""采集健康状态记录

心跳除了资产属性，还要带「各采集器最近一次结果是成功、空、降级还是失败」。
否则现场只能看到数据为空，无法区分「系统本来没有」和「采集失败/被降级」。
所有状态只保留内存快照，随心跳上报，不额外落盘。
"""
import threading
import time

_lock = threading.Lock()
_collectors = {}
_capabilities = {}


def set_capabilities(caps: dict) -> None:
    with _lock:
        _capabilities.clear()
        _capabilities.update(caps or {})


def get_capabilities() -> dict:
    with _lock:
        return dict(_capabilities)


def record(name: str, status: str, count: int = 0, reason: str = '') -> None:
    """status: ok | empty | degraded | failed"""
    with _lock:
        _collectors[name] = {
            'status': status,
            'count': int(count or 0),
            'reason': str(reason or '')[:300],
            'updatedAt': time.strftime('%Y-%m-%dT%H:%M:%S'),
        }


def snapshot() -> dict:
    with _lock:
        return {k: dict(v) for k, v in _collectors.items()}
