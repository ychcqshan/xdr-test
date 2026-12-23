# -*- coding: utf-8 -*-
"""主网卡识别：给心跳上报挑一块"真正在用"的网卡。

为什么单独成模块
----------------
原逻辑写在 main.send_heartbeat() 里，是三层嵌套循环 + 就地赋值，无法单测。
2026-12-23 现场发现 AGENT-FEFAE74DE21A406B 上报的 ipAddress 是
169.254.131.237（APIPA），根因就在那段循环：

    for interface, addrs in psutil.net_if_addrs().items():
        for addr in addrs:
            if addr.family == AF_INET and not addr.address.startswith("127."):
                ip_addr = addr.address      # ← 没有 break，最后一块胜出
            if addr.family == psutil.AF_LINK:
                mac_addr = addr.address     # ← 独立赋值，可能与 IP 不同卡

三个缺陷：
1. **无 break，最后胜出**：Windows 上 VMware / Hyper-V / WSL 的虚拟网卡
   往往排在物理网卡之后，于是上报虚拟网卡地址（192.168.x.1 这类的宿主侧地址）。
2. **IP 与 MAC 解耦**：两个 if 各自覆盖，最终 IP 可能来自最后一块有 v4 的卡、
   MAC 来自最后一块有链路层地址的卡，同一行数据自相矛盾。
3. **未排除 APIPA**：169.254.0.0/16 是 DHCP 失败时的自动地址，不可路由；
   若某块卡拿到它而另一块正常，谁排在后面就用谁的，纯看运气。

修复策略（三层兜底）
--------------------
1. **路由出口法**：UDP connect 到公网地址（不发包，内核只查路由表），
   拿到系统真正会用作出口的本机地址。这是最可靠的信号——虚拟网卡没有
   默认路由，不会被内核选中。
2. **打分枚举法**：路由法失败（完全离线）时枚举网卡打分，排除 loopback、
   排除 APIPA、虚拟网卡降权、正向关键字加权，取最高分。
3. **APIPA 兜底**：只有 APIPA 可用时如实上报 APIPA 而不是 127.0.0.1——
   前者说明链路层通了但没拿到租约，后者掩盖了问题。

MAC 一律与 IP 取自**同一块网卡**，且保持系统原生格式（Windows 是
AA-BB-CC-DD-EE-FF 连字符，Linux 是冒号），服务端按字符串存储不做归一。
"""
from __future__ import annotations

import socket
from typing import Dict, Iterable, List, Optional, Tuple

import psutil

LOOPBACK_IP = "127.0.0.1"
UNKNOWN_MAC = "00:00:00:00:00:00"

# APIPA：DHCP 拿不到租约时 Windows/Linux 都会自动配这个段，不可路由
_APIPA_PREFIX = "169.254."

# 虚拟网卡关键字。命中即降权而不是直接排除：极端情况下（只有 VPN 能通）
# 它仍是唯一可选网卡，此时上报它的地址比上报 127.0.0.1 更有价值。
_VIRTUAL_HINTS = (
    "vmware", "vmnet", "virtualbox", "vbox", "hyper-v", "vethernet",
    "wsl", "docker", "br-", "veth", "virbr", "loopback", "tap", "tun",
    "ppp", "teredo", "isatap", "hamachi", "zerotier", "tailscale",
    "wintun", "npcap", "vpn", "bluetooth", "蓝牙", "virtual",
)

# 真实物理网卡的常见命名（Windows 友好名 / Linux predictable name）
_PHYSICAL_HINTS = (
    "ethernet", "以太网", "本地连接", "wlan", "wi-fi", "wifi", "无线",
    "en", "eth", "ens", "enp", "wlp", "em", "eno",
)

# 路由探测目标：只用来让内核填路由表，不实际发数据包。
# 用多个目标是因为部分内网会屏蔽 8.8.8.8，换一个仍能命中间。
_PROBE_TARGETS = (("8.8.8.8", 80), ("223.5.5.5", 80), ("114.114.114.114", 80))


def _is_loopback(ip: str) -> bool:
    return not ip or ip.startswith("127.")


def _is_apipa(ip: str) -> bool:
    return ip.startswith(_APIPA_PREFIX)


def _is_link_local_v6(ip: str) -> bool:
    """fe80:: 段链路本地地址，同样不可跨网段路由。"""
    return ip.lower().startswith("fe80")


def _route_source_ip() -> Optional[str]:
    """让内核选出默认出口的本机地址。

    UDP socket 的 connect() 只触发路由查找，不会真的发包（SOCK_DGRAM 无握手），
    所以断网时也不会阻塞或超时，拿不到就抛 OSError，由调用方降级。
    """
    for host, port in _PROBE_TARGETS:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.settimeout(0.5)
            s.connect((host, port))
            ip = s.getsockname()[0]
            if ip and not _is_loopback(ip) and not _is_apipa(ip):
                return ip
        except OSError:
            # 该目标不可达（无默认路由 / 被防火墙拦），换下一个
            continue
        finally:
            s.close()
    return None


def _iface_name_of(ip: str, addrs_map: Dict[str, List]) -> Optional[str]:
    """按地址反查网卡名，用于取同一块卡的 MAC。"""
    for name, addrs in addrs_map.items():
        for addr in addrs:
            if addr.family == socket.AF_INET and addr.address == ip:
                return name
    return None


def _mac_of(name: Optional[str], addrs_map: Dict[str, List]) -> str:
    """取指定网卡的 MAC，保持系统原生格式。"""
    if not name:
        return UNKNOWN_MAC
    for addr in addrs_map.get(name, []):
        if addr.family == psutil.AF_LINK and addr.address:
            mac = addr.address.strip()
            # Windows 上某些虚拟适配器会返回全零
            if mac and mac.replace("-", "").replace(":", "").strip("0"):
                return mac
    return UNKNOWN_MAC


def _score(name: str, ip: str, is_up: bool) -> int:
    """给候选网卡打分，分数越高越可能是"主网卡"。

    权重设计要点：APIPA 的惩罚必须**远大于**虚拟网卡降权。
    APIPA 意味着"这块卡根本没拿到网络"，虚拟网卡只是"地址对管理端无意义"。
    两者若接近会出现倒挂（VPN 隧道 -40 反而比 APIPA -50 更差），于是设备
    同时有 VPN 和一块 APIPA 网卡时会错误地选 APIPA——Go 侧同类测试已抓到过。
    """
    score = 0
    lname = name.lower()

    if not is_up:
        score -= 1000                     # 网卡是 Down 的，几乎可直接排除
    if _is_apipa(ip):
        score -= 200                      # 拿不到 DHCP 租约，这块卡不可用

    if any(h in lname for h in _VIRTUAL_HINTS):
        score -= 40                       # 虚拟网卡：宿主侧地址，对管理端无意义
    if any(h in lname for h in _PHYSICAL_HINTS):
        score += 20                       # 命名像物理网卡

    # 私有段比公网段更像内网主网卡（企业终端绝大多数如此），仅作微调
    if ip.startswith(("192.168.", "10.")):
        score += 5
    elif ip.startswith("172."):
        # 172.16-31 才是私有段，172.32+ 是公网，粗略区分
        try:
            second = int(ip.split(".")[1])
            if 16 <= second <= 31:
                score += 5
        except (IndexError, ValueError):
            pass

    return score


def primary_network() -> Tuple[str, str]:
    """返回 (ipAddress, macAddress)，两者保证来自同一块网卡。

    优先级：路由出口法 → 打分枚举法 → APIPA 兜底 → 127.0.0.1。
    """
    try:
        addrs_map = psutil.net_if_addrs()
    except Exception:
        addrs_map = {}

    try:
        stats = psutil.net_if_stats()
    except Exception:
        stats = {}

    # ---- 第一层：路由出口法 ----
    # 这里再校验一次，不只依赖 _route_source_ip 内部的过滤：外层是最后一道
    # 关口，将来内层改动/被替换时不会把 APIPA 当成有效主网卡透传出去。
    route_ip = _route_source_ip()
    if route_ip and not _is_loopback(route_ip) and not _is_apipa(route_ip):
        name = _iface_name_of(route_ip, addrs_map)
        return route_ip, _mac_of(name, addrs_map)

    # ---- 第二层：打分枚举 ----
    candidates: List[Tuple[int, str, str]] = []   # (score, ip, name)
    for name, addrs in addrs_map.items():
        is_up = bool(stats[name].isup) if name in stats else True
        for addr in addrs:
            if addr.family != socket.AF_INET:
                continue
            ip = (addr.address or "").strip()
            if not ip or _is_loopback(ip) or _is_link_local_v6(ip):
                continue
            candidates.append((_score(name, ip, is_up), ip, name))

    # 排除 APIPA 后仍有候选 → 只在这些里面挑
    usable = [c for c in candidates if not _is_apipa(c[1])]
    pool = usable or candidates

    if pool:
        pool.sort(key=lambda c: c[0], reverse=True)
        _, best_ip, best_name = pool[0]
        return best_ip, _mac_of(best_name, addrs_map)

    # ---- 第三层：彻底没有 v4 地址 ----
    return LOOPBACK_IP, UNKNOWN_MAC
