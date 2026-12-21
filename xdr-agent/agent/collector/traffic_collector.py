try:
    from scapy.all import sniff, IP, UDP, DNS, DNSQR
    SCAPY_AVAILABLE = True
except Exception:  # Win7 产线刻意不打 scapy：缺 Npcap 时导入失败也要能起来
    sniff = IP = UDP = DNS = DNSQR = None
    SCAPY_AVAILABLE = False

import logging
import threading
import time
from datetime import datetime
from .base import BaseCollector

logger = logging.getLogger(__name__)

# 单次上报的会话上限。旧版把每个五元组都当一条记录上报，一次采集轻松 400+ 条，
# 服务端按分钟累积到每天几十万行，查询越来越慢；按目的聚合后天然降到几十条。
MAX_FLOWS = 200

# 这些网卡名字出现在候选列表里说明"选错了"：Loopback / Hyper-V / VPN / 虚拟网桥
# 都抓不到真实业务流量。scapy 的 conf.iface 在多网卡机器上经常默认指向其中之一，
# 这是"流量一直为空"的首要原因（Win10 上尤其明显）。
_BAD_IFACE_HINTS = (
    'loopback', 'npf_loopback', 'vmware', 'virtualbox', 'hyper-v', 'vethernet',
    'tap-', 'tun', 'wintun', 'wireguard', 'zerotier', 'tailscale',
    'bluetooth', 'teredo', 'isatap', 'pseudo',
)


def _pick_physical_iface():
    """挑一个真正能抓到业务流量的网卡。

    为什么不能直接用 scapy 默认网卡：
        scapy 在 Windows 上依赖 Npcap 的接口顺序，多网卡机器常把 Loopback 或
        Hyper-V 虚拟网卡排在前面。对它们 sniff 不会报错、也不会抛异常，
        只是永远收到 0 个包 —— 表现为"流量页空白"，而日志里没有任何异常，
        属于最难查的一类问题。
    判定顺序：
        1) 有 IPv4 地址、非回环、名字不含虚拟化关键字的；
        2) 其中优先"已启用且有默认网关"的（真正在用的那块）；
        3) 都不满足就返回 None，交回 scapy 默认（比完全不抓强）。
    """
    try:
        from scapy.all import conf, get_if_list, get_if_addr
    except Exception:
        return None

    candidates = []
    try:
        ifaces = get_if_list()
    except Exception:
        return None

    for name in ifaces:
        low = str(name).lower()
        if any(h in low for h in _BAD_IFACE_HINTS):
            continue
        try:
            addr = get_if_addr(name)
        except Exception:
            continue
        # 没地址的网卡（未连接/未配置）抓不到东西；169.254 是 APIPA，也不是业务网段
        if not addr or addr == '0.0.0.0' or addr.startswith('127.') or addr.startswith('169.254.'):
            continue
        # 打分：有默认网关 > 普通内网地址
        score = 0
        try:
            gw = conf.route.route('0.0.0.0')[2] if conf.route else None
            if gw and gw != '0.0.0.0':
                # 该网卡的路由是否覆盖默认网关
                out_iface = conf.route.route(gw)[0]
                if out_iface == name:
                    score += 10
        except Exception:
            pass
        if addr.startswith('192.168.') or addr.startswith('10.') or addr.startswith('172.'):
            score += 1
        candidates.append((score, name, addr))

    if not candidates:
        return None
    candidates.sort(key=lambda x: (-x[0], x[1]))
    return candidates[0][1]


class TrafficCollector(BaseCollector):
    """
    使用 Scapy 开启网卡混杂模式采集流量元数据，辅助拓扑生成

    上报口径：按 (源IP, 目的IP, 目的端口, 协议) 聚合，count 是报文/连接计数，
    sessions 是这段时间内出现过的不同源端口数（用来区分"一条长连接"和"反复重连"）。
    逐五元组落库没有审计价值，只会把库撑满。
    """
    def name(self) -> str:
        return "TRAFFIC"

    def __init__(self):
        self.connections = {}  # {(src, sport, dst, dport, proto): count}
        self.dns_queries = []
        self.lock = threading.Lock()
        self._stop_event = threading.Event()
        self._sniffer_thread = None
        self._iface = None
        # 嗅探线程的可观测状态：collect() 会把它带进上报数据，
        # 让"确实没流量"与"抓包线程根本没起来/已死"在页面上可区分。
        self._sniffer_alive = False
        self._sniffer_error = ''
        self._last_packet_ts = 0.0
        self._started_at = 0.0
        # 累计抓到的报文数（不清零）：用来判断"网卡绑定成功但一个包都收不到"
        self._total_packets = 0

    def _packet_callback(self, pkt):
        self._last_packet_ts = time.time()
        self._total_packets += 1
        if IP in pkt:
            src = pkt[IP].src
            dst = pkt[IP].dst
            proto = pkt[IP].proto
            sport = pkt.sport if hasattr(pkt, 'sport') else 0
            dport = pkt.dport if hasattr(pkt, 'dport') else 0

            # DNS 检测
            if pkt.haslayer(DNSQR) and pkt.haslayer(UDP) and dport == 53:
                qname = pkt[DNSQR].qname
                qname_str = qname.decode('utf-8', errors='ignore') if isinstance(qname, bytes) else str(qname)
                if qname_str.endswith('.'):
                    qname_str = qname_str[:-1]
                with self.lock:
                    if len(self.dns_queries) < 100:
                        self.dns_queries.append({
                            "querydnsname": qname_str,
                            "timestamp": datetime.now().isoformat()
                        })

            key = (src, sport, dst, dport, proto)
            with self.lock:
                self.connections[key] = self.connections.get(key, 0) + 1

    def start_sniffing(self, iface=None):
        if not SCAPY_AVAILABLE:
            # Win7 产线不带 scapy（需旧版 Npcap 0.99x，新版要求 Win10+），
            # 硬上只会让整个 Agent 在导入阶段崩掉，这里降级为"不采集流量"。
            logger.warning("未安装 scapy，流量采集不可用；资产/告警上报不受影响")
            self._sniffer_error = 'scapy 不可用（Win7 产线不带抓包依赖）'
            return

        # 不指定 iface 时 scapy 会挑默认网卡，多网卡机器上常落在 Loopback/Hyper-V，
        # 表现是"永远 0 个包且无异常"。这里主动选一块物理网卡。
        if iface is None:
            iface = _pick_physical_iface()
        self._iface = iface
        if iface:
            logger.info(f"流量嗅探绑定网卡: {iface}")
        else:
            logger.warning("未找到可用的物理网卡，退回 scapy 默认网卡（可能抓不到流量）")

        def run():
            nonlocal iface
            self._started_at = time.time()
            # promisc=True 开启混杂模式
            while not self._stop_event.is_set():
                try:
                    self._sniffer_alive = True
                    sniff(iface=iface, prn=self._packet_callback, store=0, promisc=True,
                          stop_filter=lambda x: self._stop_event.is_set())
                    # sniff 正常返回 = stop_filter 命中或网卡被拔；退出循环
                    self._sniffer_alive = False
                    break
                except Exception as e:
                    self._sniffer_alive = False
                    self._sniffer_error = f'{type(e).__name__}: {e}'
                    logger.warning(f"流量嗅探中断（需 Npcap 与管理员权限）: {e}")
                    if self._stop_event.is_set():
                        break
                    # 网卡被禁用/切换（如插拔网线、休眠唤醒）会让 sniff 抛异常。
                    # 老实现直接退出线程，从此永久不再抓包，页面上就是"流量再也不来了"。
                    # 这里 30 秒后重试，并重新挑一次网卡。
                    self._stop_event.wait(30)
                    if self._stop_event.is_set():
                        break
                    new_iface = _pick_physical_iface()
                    if new_iface and new_iface != iface:
                        logger.info(f"流量嗅探切换网卡: {iface} -> {new_iface}")
                        iface = new_iface
                        self._iface = new_iface

        self._sniffer_thread = threading.Thread(target=run, daemon=True)
        self._sniffer_thread.start()

    def collect(self):
        now_ts = datetime.now().isoformat()
        with self.lock:
            agg = {}
            for (src, sport, dst, dport, proto), count in self.connections.items():
                k = (src, dst, dport, proto)
                row = agg.get(k)
                if row is None:
                    row = agg[k] = {
                        "srcIp": src,
                        "dstIp": dst,
                        "dstPort": dport,
                        "protocol": proto,
                        "count": 0,
                        "sessions": 0,
                        "timestamp": now_ts,
                    }
                row["count"] += count
                row["sessions"] += 1

            # 只保留流量最大的 MAX_FLOWS 条：单次采集的长尾噪声对审计没有增量信息
            snapshot = sorted(agg.values(), key=lambda r: r["count"], reverse=True)[:MAX_FLOWS]
            # 重置计数，保证每次上报都是"这一周期的增量"
            self.connections.clear()

            dns_snapshot = self.dns_queries[:]
            self.dns_queries.clear()

        return {
            "connections": snapshot,
            "dns": dns_snapshot,
            "timestamp": now_ts,
            # 抓包健康度：服务端/main.py 用它区分"没有流量"与"抓不到"
            "snifferAlive": self._sniffer_alive,
            "snifferError": self._sniffer_error,
            "snifferIface": self._iface or '',
            "packetsSeen": self._total_packets,
        }

    def stop(self):
        self._stop_event.set()
