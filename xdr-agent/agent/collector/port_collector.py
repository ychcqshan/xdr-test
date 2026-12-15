import logging
import psutil
from datetime import datetime
from .base import BaseCollector

logger = logging.getLogger(__name__)


class PortCollector(BaseCollector):
    """
    采集系统端口开放情况并关联进程名
    """
    def name(self) -> str:
        return "NETWORK"  # Align with backend AssetType

    def collect(self):
        ports = []
        statuses = {}
        try:
            connections = psutil.net_connections(kind='inet')
            for conn in connections:
                if conn.status in ['LISTEN', 'ESTABLISHED']:
                    statuses[conn.status] = statuses.get(conn.status, 0) + 1
                    port_info = {
                        "localAddr": f"{conn.laddr.ip}:{conn.laddr.port}",
                        "remoteAddr": f"{conn.raddr.ip}:{conn.raddr.port}" if conn.raddr else None,
                        "status": conn.status,
                        "pid": conn.pid,
                        "protocol": "TCP" if conn.type == 1 else "UDP"
                    }

                    # 尝试关联进程名；同时输出 processName 供基线 PORT 使用
                    if conn.pid:
                        try:
                            pname = psutil.Process(conn.pid).name()
                            port_info["processName"] = pname
                        except (psutil.NoSuchProcess, psutil.AccessDenied):
                            port_info["processName"] = "unknown"
                    else:
                        port_info["processName"] = "system"

                    ports.append(port_info)
        except Exception as e:
            logger.debug(f"[PortCollector] 端口采集异常: {e}")

        # 高频采集不打 INFO：60s 一次 × 10 行会刷屏；只标 debug，摘要单行输出
        logger.debug(f"[PortCollector] 采集到 {len(ports)} 条端口记录 {statuses}")
        for i, p in enumerate(ports[:10]):
            logger.debug(f"  [{i+1}] {p.get('protocol')} {p.get('localAddr')} -> "
                         f"{p.get('remoteAddr')} ({p.get('processName')}) [{p.get('status')}]")

        return {
            "ports": ports,
            "timestamp": datetime.now().isoformat()
        }
