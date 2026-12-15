import logging
import psutil
from datetime import datetime

logger = logging.getLogger('xdr-agent')
from .base import BaseCollector

class ProcessCollector(BaseCollector):
    """
    采集进程详情，包括命令行、用户、资源占用等
    """
    def __init__(self):
        # psutil 的 cpu_percent 是"距上次调用"的差值，新进程第一次调用恒为 0；
        # 先预热一遍，这样首个采集周期之后的 cpuPercent 才是真实值而不是恒 0。
        self._primed = False

    def name(self) -> str:
        return "PROCESS"

    def collect(self):
        if not self._primed:
            try:
                for proc in psutil.process_iter():
                    try:
                        proc.cpu_percent(None)
                    except (psutil.NoSuchProcess, psutil.AccessDenied):
                        continue
                self._primed = True
            except Exception as e:
                logger.debug(f"[PROCESS] cpu_percent 预热失败: {e}")

        processes = []
        for proc in psutil.process_iter(['pid', 'name', 'username', 'status', 'create_time', 'cpu_percent', 'memory_percent']):
            try:
                pinfo = proc.info
                # 额外获取命令行参数
                try:
                    pinfo['cmdline'] = " ".join(proc.cmdline())
                except (psutil.AccessDenied, psutil.NoSuchProcess):
                    pinfo['cmdline'] = ""
                
                # 获取可执行文件路径
                try:
                    pinfo['path'] = proc.exe()
                except (psutil.AccessDenied, psutil.NoSuchProcess):
                    pinfo['path'] = ""
                
                # 转换启动时间为 ISO 格式并对齐前端字段名
                if pinfo.get('create_time'):
                    pinfo['createTime'] = datetime.fromtimestamp(pinfo['create_time']).isoformat()
                else:
                    pinfo['createTime'] = ""
                pinfo.pop('create_time', None)

                # 将使用率字段转为驼峰
                pinfo['cpuPercent'] = pinfo.pop('cpu_percent', 0.0)
                pinfo['memoryPercent'] = pinfo.pop('memory_percent', 0.0)
                
                processes.append(pinfo)
            except (psutil.NoSuchProcess, psutil.AccessDenied, psutil.ZombieProcess):
                pass
        
        logger.debug(f"[PROCESS] 采集到 {len(processes)} 个进程")
        for p in processes[:10]:
            logger.debug(f"  -> PID={p.get('pid')} Name={p.get('name')} User={p.get('username')}")

        return {
            "processes": processes,
            "count": len(processes),
            "timestamp": datetime.now().isoformat()
        }
