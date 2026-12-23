# -*- coding: utf-8 -*-
"""netinfo.primary_network() 回归测试（探针主网卡识别）。

背景：2026-12-23 现场 AGENT-FEFAE74DE21A406B 上报 ipAddress=169.254.131.237
（APIPA），根因是 send_heartbeat() 里的枚举循环无 break、最后一块网卡胜出。
本测试用伪造的 psutil 返回覆盖各类网卡布局，锁住修复行为。

跑法：
    D:/programs/anaconda3/python.exe scripts/netinfo_test.py
"""
import sys
import os
import socket
import types

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'xdr-agent'))

import psutil

from agent.core import netinfo


class FakeAddr:
    def __init__(self, address, family):
        self.address = address
        self.family = family


class FakeStat:
    def __init__(self, isup=True):
        self.isup = isup


def build(addrs_map, up_map=None):
    """构造 psutil 的两个返回值替身。"""
    up_map = up_map or {}
    return (
        {k: list(v) for k, v in addrs_map.items()},
        {k: FakeStat(up_map.get(k, True)) for k in addrs_map},
    )


class Patcher:
    """临时替换 psutil.net_if_addrs / net_if_stats / 路由探测。"""

    def __init__(self, addrs_map, up_map=None, route_ip=None):
        self.addrs_map, self.stats_map = build(addrs_map, up_map)
        self.route_ip = route_ip

    def __enter__(self):
        self._a = psutil.net_if_addrs
        self._s = psutil.net_if_stats
        self._r = netinfo._route_source_ip
        psutil.net_if_addrs = lambda: self.addrs_map
        psutil.net_if_stats = lambda: self.stats_map
        netinfo._route_source_ip = lambda: self.route_ip
        return self

    def __exit__(self, *exc):
        psutil.net_if_addrs = self._a
        psutil.net_if_stats = self._s
        netinfo._route_source_ip = self._r
        return False


results = []


def check(name, got, want, note=""):
    ok = got == want
    results.append((ok, name, got, want, note))
    flag = "PASS" if ok else "FAIL"
    print(f"[{flag}] {name}")
    if not ok:
        print(f"       实际={got!r}  期望={want!r}  {note}")


# ---------------------------------------------------------------- 路由法
def test_route_wins():
    """路由出口法命中时直接采用，且 MAC 取自同一块卡。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-01", psutil.AF_LINK)],
        "VMware Network Adapter VMnet8": [
            FakeAddr("192.168.220.1", socket.AF_INET),
            FakeAddr("00-50-56-C0-00-08", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip="192.168.1.50"):
        got = netinfo.primary_network()
    check("路由法：选中真实网卡而非 VMware", got, ("192.168.1.50", "AA-BB-CC-DD-EE-01"))


def test_route_picks_matching_mac():
    """路由法选中非首块网卡时，MAC 必须是同一块的。"""
    addrs = {
        "WLAN": [FakeAddr("192.168.1.77", socket.AF_INET),
                 FakeAddr("11-22-33-44-55-66", psutil.AF_LINK)],
        "以太网": [FakeAddr("10.0.0.9", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-02", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip="10.0.0.9"):
        got = netinfo.primary_network()
    check("路由法：IP/MAC 同卡（选以太网不取 WLAN 的 MAC）",
          got, ("10.0.0.9", "AA-BB-CC-DD-EE-02"))


def test_vpn_beats_apipa():
    """VPN 隧道与 APIPA 网卡共存时，应选 VPN 而非 APIPA。

    这条是本轮实测抓出来的倒挂：若虚拟网卡降权(-40)与 APIPA 惩罚(-50)太接近，
    tun0 会比 APIPA 卡得分更低，于是选中不可路由的 169.254 地址。
    权重已改为 APIPA -200 / 虚拟 -40，此处锁住不再回退。
    """
    addrs = {
        "以太网": [FakeAddr("169.254.131.237", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-05", psutil.AF_LINK)],
        "tun0": [FakeAddr("10.8.0.6", socket.AF_INET),
                 FakeAddr("00-00-00-00-00-06", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("VPN 与 APIPA 共存时选 VPN", got[0], "10.8.0.6")


def test_route_rejects_apipa():
    """路由法若返回 APIPA 视为失败，降级到打分法。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-01", psutil.AF_LINK)],
    }
    # 路由返回 APIPA 属于不可用信号
    with Patcher(addrs, route_ip="169.254.131.237"):
        got = netinfo.primary_network()
    check("路由法返回 APIPA 时降级，最终仍给出可用地址",
          got[0], "192.168.1.50")


# ---------------------------------------------------------------- 打分法
def test_score_beats_virtual():
    """无路由时按分数选：物理网卡优先于虚拟网卡。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-01", psutil.AF_LINK)],
        "VMware Network Adapter VMnet8": [
            FakeAddr("192.168.220.1", socket.AF_INET),
            FakeAddr("00-50-56-C0-00-08", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("打分法：物理网卡胜过 VMware 虚拟网卡",
          got, ("192.168.1.50", "AA-BB-CC-DD-EE-01"))


def test_score_beats_apipa():
    """无路由时，APIPA 网卡不该压过正常网卡。"""
    addrs = {
        "以太网": [FakeAddr("169.254.131.237", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-02", psutil.AF_LINK)],
        "WLAN": [FakeAddr("192.168.1.77", socket.AF_INET),
                 FakeAddr("11-22-33-44-55-66", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("打分法：避开 APIPA，选中 WLAN",
          got, ("192.168.1.77", "11-22-33-44-55-66"))


def test_score_penalizes_down():
    """Down 掉的网卡即使名字像物理卡也不该被选中。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-01", psutil.AF_LINK)],
        "WLAN": [FakeAddr("192.168.1.77", socket.AF_INET),
                 FakeAddr("11-22-33-44-55-66", psutil.AF_LINK)],
    }
    with Patcher(addrs, up_map={"以太网": False}, route_ip=None):
        got = netinfo.primary_network()
    check("打分法：Down 的以太网让位给 WLAN",
          got, ("192.168.1.77", "11-22-33-44-55-66"))


def test_public_ip_allowed():
    """公网地址是合法候选（终端直连公网的情况）。"""
    addrs = {
        "以太网": [FakeAddr("203.0.113.9", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-09", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("打分法：公网地址可用", got, ("203.0.113.9", "AA-BB-CC-DD-EE-09"))


# ---------------------------------------------------------------- 兜底
def test_only_apipa_reported_as_is():
    """只有 APIPA 时如实上报 APIPA，不要伪装成 127.0.0.1。

    前者说明链路层通、没拿到 DHCP 租约，是有效诊断信息；
    上报 127.0.0.1 会让现场以为探针挂了。
    """
    addrs = {
        "以太网": [FakeAddr("169.254.131.237", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-03", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("只有 APIPA 时如实上报", got, ("169.254.131.237", "AA-BB-CC-DD-EE-03"))


def test_no_ipv4():
    """完全没有 IPv4 时回落 127.0.0.1 + 全零 MAC。"""
    addrs = {"以太网": [FakeAddr("AA-BB-CC-DD-EE-04", psutil.AF_LINK)]}
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("无 IPv4 回落 loopback", got, ("127.0.0.1", "00:00:00:00:00:00"))


def test_empty_interfaces():
    """网卡列表为空不抛异常。"""
    with Patcher({}, route_ip=None):
        got = netinfo.primary_network()
    check("空网卡列表不崩", got, ("127.0.0.1", "00:00:00:00:00:00"))


def test_zero_mac_falls_back():
    """全零 MAC 视为无效，回落 UNKNOWN_MAC。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("00-00-00-00-00-00", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip="192.168.1.50"):
        got = netinfo.primary_network()
    check("全零 MAC 回落 UNKNOWN", got, ("192.168.1.50", "00:00:00:00:00:00"))


def test_loopback_ignored():
    """loopback 地址不得作为主网卡。"""
    addrs = {
        "Loopback Pseudo-Interface 1": [FakeAddr("127.0.0.1", socket.AF_INET)],
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-01", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("忽略 loopback", got[0], "192.168.1.50")


def test_no_mutation_of_input():
    """不得就地修改 psutil 返回的字典。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA-BB-CC-DD-EE-01", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip="192.168.1.50"):
        before = len(addrs["以太网"])
        netinfo.primary_network()
        after = len(addrs["以太网"])
    check("不修改输入网卡列表", after, before)


def test_linux_style_names():
    """Linux predictable name（enp3s0）应被识别为物理网卡。"""
    addrs = {
        "docker0": [FakeAddr("172.17.0.1", socket.AF_INET),
                    FakeAddr("02:42:ac:11:00:02", psutil.AF_LINK)],
        "enp3s0": [FakeAddr("192.168.1.60", socket.AF_INET),
                   FakeAddr("aa:bb:cc:dd:ee:60", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip=None):
        got = netinfo.primary_network()
    check("Linux：enp3s0 胜过 docker0",
          got, ("192.168.1.60", "aa:bb:cc:dd:ee:60"))


def test_mac_format_preserved():
    """MAC 保持系统原生格式，不做归一化。"""
    addrs = {
        "以太网": [FakeAddr("192.168.1.50", socket.AF_INET),
                   FakeAddr("AA:BB:CC:DD:EE:01", psutil.AF_LINK)],
    }
    with Patcher(addrs, route_ip="192.168.1.50"):
        got = netinfo.primary_network()
    check("MAC 冒号格式保持", got[1], "AA:BB:CC:DD:EE:01")


if __name__ == '__main__':
    tests = [v for k, v in sorted(globals().items()) if k.startswith('test_')]
    for t in tests:
        t()
    passed = sum(1 for r in results if r[0])
    total = len(results)
    print(f"\n{'='*50}\n{passed}/{total} 通过")
    if passed != total:
        print("失败项：")
        for ok, name, got, want, note in results:
            if not ok:
                print(f"  - {name}: 实际={got!r} 期望={want!r}")
        sys.exit(1)
