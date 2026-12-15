import logging
import platform
import socket
from datetime import datetime

import psutil

from .base import BaseCollector

logger = logging.getLogger('xdr-agent')


class HostCollector(BaseCollector):
    """
    采集主机的基础信息与硬件参数

    逐项降级：部分麒麟/ARM 内核上 psutil.cpu_freq() 会抛 NotImplementedError，
    原实现一个 try 包住全部字段，导致整条 HOST 数据变成 {"error": ...}，
    内存/磁盘/主机名也一起丢掉。现在每项独立 try，缺失字段给 0/空值并标注 degraded。
    """
    def name(self) -> str:
        return "HOST"

    def collect(self):
        degraded = []

        cpu_info = {
            "brand": "",
            "arch": (platform.machine() or "").lower(),
            "physical_cores": 0,
            "total_cores": 0,
            "freq_mhz": 0,
        }
        try:
            cpu_info["brand"] = platform.processor() or ""
        except Exception:
            pass
        try:
            cpu_info["physical_cores"] = psutil.cpu_count(logical=False) or 0
            cpu_info["total_cores"] = psutil.cpu_count(logical=True) or 0
        except Exception as e:
            degraded.append(f"cpu_count: {e}")
        try:
            freq = psutil.cpu_freq()
            if freq:
                cpu_info["freq_mhz"] = freq.max or freq.current or 0
        except Exception as e:
            degraded.append(f"cpu_freq: {e}")

        memory_info = {"total": 0, "available": 0, "percent": 0}
        try:
            mem = psutil.virtual_memory()
            memory_info = {
                "total": mem.total,
                "available": mem.available,
                "percent": mem.percent
            }
        except Exception as e:
            degraded.append(f"memory: {e}")

        disks = []
        try:
            for part in psutil.disk_partitions():
                try:
                    usage = psutil.disk_usage(part.mountpoint)
                    disks.append({
                        "device": part.device,
                        "mountpoint": part.mountpoint,
                        "fstype": part.fstype,
                        "total": usage.total,
                        "percent": usage.percent
                    })
                except Exception:
                    continue
        except Exception as e:
            degraded.append(f"disks: {e}")

        try:
            hostname = socket.gethostname()
        except Exception:
            hostname = ""
        try:
            boot_time = datetime.fromtimestamp(psutil.boot_time()).isoformat()
        except Exception:
            boot_time = ""

        result = {
            "hostname": hostname,
            "os": platform.system(),
            "os_version": platform.version(),
            "os_release": platform.release(),
            "boot_time": boot_time,
            "cpu": cpu_info,
            "memory": memory_info,
            "disks": disks,
            "timestamp": datetime.now().isoformat()
        }
        if degraded:
            result["degraded"] = degraded
        return result
