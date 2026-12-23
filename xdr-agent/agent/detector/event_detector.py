import threading
import time
import os
import json
import logging
from datetime import datetime, timedelta
import xml.etree.ElementTree as ET

from agent.core.config import get_base_path
from agent.core.procutil import run_text
from agent.detector.ps_analyzer import analyze as analyze_ps

logger = logging.getLogger('xdr-agent')

class EventDetector(threading.Thread):
    """
    基于 Windows EventViewer 的实时事件检测引擎 (Queue A)
    - 负责拉取 4104 (PowerShell Script Block)
    - 负责拉取关键注册表/服务创建事件
    """
    def __init__(self, callback):
        super().__init__(daemon=True)
        self.callback = callback
        self.running = False
        self.poll_interval = 10
        self.last_ts_powershell = datetime.utcnow() - timedelta(seconds=self.poll_interval)
        self.last_record_id = 0
        # 4104 游标持久化：重启后不重复上报最近 15 条，也不丢重启窗口内的事件
        self._state_file = os.path.join(get_base_path(), 'cache', 'event_detector_state.json')
        self._load_cursor()

    def _load_cursor(self):
        try:
            with open(self._state_file, 'r', encoding='utf-8') as f:
                data = json.load(f) or {}
            self.last_record_id = int(data.get('4104_last_record_id') or 0)
        except Exception:
            self.last_record_id = 0

    def _save_cursor(self):
        try:
            os.makedirs(os.path.dirname(self._state_file), exist_ok=True)
            tmp = self._state_file + '.tmp'
            with open(tmp, 'w', encoding='utf-8') as f:
                json.dump({'4104_last_record_id': self.last_record_id}, f)
            os.replace(tmp, self._state_file)
        except Exception as e:
            logger.debug(f"EventDetector: 保存 4104 游标失败: {e}")

    def start(self):
        self.running = True
        logger.info("启动 EventDetector (4104 事件与行为拦截)...")
        super().start()

    def stop(self):
        self.running = False

    def run(self):
        import platform
        if platform.system() != "Windows":
            logger.info("EventDetector 只在 Windows 平台运行.")
            return

        while self.running:
            try:
                self._poll_powershell_4104()
            except Exception as e:
                logger.error(f"EventDetector 轮询失败: {e}")
            time.sleep(self.poll_interval)

    def _poll_powershell_4104(self):
        """拉取 Microsoft-Windows-PowerShell/Operational 中的 4104 事件"""
        # query = f"*[System[(EventID=4104) and TimeCreated[timediff(@SystemTime) <= {self.poll_interval * 1000}]]]"
        # 简单使用 wevtutil 根据 Record Number 查询增量，或 TimeCreated 进行查询
        # 为了兼容性，我们直接查最近 10 条并用时间戳过滤
        cmd = 'wevtutil qe Microsoft-Windows-PowerShell/Operational /q:"*[System[(EventID=4104)]]" /f:xml /rd:true /c:15'
        changed = False
        try:
            output = run_text(cmd, shell=True, timeout=15)
            if not output.strip():
                return

            # wevtutil 输出结构可能是独立的 <Event> 节点拼在一起，需要伪装成根节点才能解析 XML
            events_xml = f"<Events>{output}</Events>"
            root = ET.fromstring(events_xml)
            
            ns = {'ns': 'http://schemas.microsoft.com/win/2004/08/events/event'}
            
            for event in root.findall('ns:Event', ns):
                system = event.find('ns:System', ns)
                if system is None: continue
                
                # 获取时间与 RecordID 避免重复处理
                time_created = system.find('ns:TimeCreated', ns)
                record_id_elem = system.find('ns:EventRecordID', ns)
                
                if time_created is None or record_id_elem is None: continue
                
                record_id = int(record_id_elem.text)
                if record_id <= self.last_record_id:
                    continue
                
                sys_time_str = time_created.attrib.get('SystemTime', '')
                if not sys_time_str: continue

                # 解析 2024-03-29T10:00:00.000000Z
                try:
                    sys_time = datetime.strptime(sys_time_str[:19], "%Y-%m-%dT%H:%M:%S")
                    if sys_time <= self.last_ts_powershell:
                        continue
                except:
                    pass

                # 更新最新游标
                if record_id > self.last_record_id:
                    self.last_record_id = record_id
                    changed = True
                    
                # 提取明文脚本 (4104 的明文通常在 EventData 的 ScriptBlockText)
                event_data = event.find('ns:EventData', ns)
                script_block = ""
                # 4104 除了脚本正文，还带这些"谁在执行"的线索，一并取出来
                extra = {}
                if event_data is not None:
                    for data in event_data.findall('ns:Data', ns):
                        name = data.attrib.get('Name')
                        if name == 'ScriptBlockText' and data.text:
                            script_block = data.text
                        elif name in ('ScriptBlockId', 'Path', 'MessageNumber',
                                      'MessageTotal', 'UserID') and data.text:
                            extra[name] = data.text

                if not script_block or not script_block.strip():
                    continue

                # ---- 意图提炼 + 误报判定 ----
                # 线上 11 条「可疑 PowerShell 脚本块」全部是 NetSecurity 模块自动生成的
                # 参数装配样板，命中原因只是脚本里出现 DnsSecIPSec**Enc**ryptionType
                # 这类参数名，被 "enc" 子串匹配当成了编码命令。这里改为语义判定。
                try:
                    intel = analyze_ps(script_block)
                except Exception as e:
                    logger.warning(f"PowerShell 脚本分析失败，按原逻辑上报: {e}")
                    intel = {'benign': False, 'risky': [], 'one_liner': '',
                             'evidence': (script_block or '')[:600],
                             'cmdlets': [], 'decoded': None,
                             'generated': False, 'family': None}

                # 良性判定：模块自动生成的样板 + 无高危特征 → 不上报告警，
                # 只记 debug。这类事件每天会产生几十条，报上去只会让运维对告警疲劳。
                if intel.get('benign'):
                    logger.debug(
                        "忽略自动生成/只读类 PowerShell 脚本块（%s）: %s",
                        intel.get('family') or '无恶意特征',
                        (intel.get('one_liner') or '')[:80])
                    continue

                risky = intel.get('risky') or []
                alert = {
                    "type": "POWERSHELL_SCRIPT_BLOCK",
                    "event_id": 4104,
                    "module": "PowerShell",
                    # cmd 字段给一段"有信息量"的证据，而不是无脑截前 1000 字符。
                    # 原实现取 script_block[:1000]，而真实脚本 6.7k~16.4k 字符，
                    # 且 90% 是重复的参数装配，运维看到的就是一堆看不懂的样板。
                    "cmd": intel.get('evidence') or script_block[:1000],
                    "details": script_block,
                    "summary": intel.get('one_liner') or '',
                    "cmdlets": intel.get('cmdlets') or [],
                    "riskyHits": risky,
                    "decodedCommand": intel.get('decoded'),
                    "generated": bool(intel.get('generated')),
                    "scriptBlockId": extra.get('ScriptBlockId'),
                    "scriptPath": extra.get('Path'),
                    # 4104 的 MessageNumber/Total 能看出这条是脚本的第几段，
                    # 便于把被 PowerShell 拆分的长脚本重新拼起来看
                    "messageNumber": extra.get('MessageNumber'),
                    "messageTotal": extra.get('MessageTotal'),
                    "timestamp": sys_time_str,
                    "action": "DETECTED",
                    # 只有命中真实高危特征才给 HIGH/CRITICAL；否则降为 LOW，
                    # 避免"每条都是 HIGH"导致分级失效
                    "severity": ("CRITICAL" if len(risky) >= 2 else "HIGH") if risky else "LOW",
                    "message": ("Suspicious PowerShell ScriptBlock Detected"
                                if risky else "PowerShell ScriptBlock Recorded"),
                }

                if self.callback:
                    # 复用 main 中的 report_alert 上报
                    self.callback(alert)

            if changed:
                self._save_cursor()
            self.last_ts_powershell = datetime.utcnow()
        except Exception as e:
            logger.warning(f"EventDetector: 4104 轮询失败，将按周期重试: {e}")
