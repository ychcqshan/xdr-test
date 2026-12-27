#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""验证 IP 筛选修复：界面能看到的 IP，筛选也必须能筛到。

修复前的问题：alert.ip_address 存量全是 NULL，但列表展示时 backfillOwners
会从资产库把 IP 补进内存对象——界面每行都有 IP，按 IP 一筛却是 0 条。
展示口径与筛选口径不一致，用户判定筛选是假的。

本脚本从"界面真实看到的 IP"出发（先取列表，收集 ipAddress 实际取值），
再逐个用该值去筛，要求命中数 > 0 且结果里每一行都真的含有该 IP。
这样测的是用户的实际体验，不是我以为的口径。
"""
import json
import sys
import urllib.parse
import urllib.request

BASE = "http://localhost:8004"
PASS = FAIL = 0
FAILURES = []


def check(ok, label, detail=""):
    global PASS, FAIL
    if ok:
        PASS += 1
        print(f"  PASS  {label}")
    else:
        FAIL += 1
        FAILURES.append(f"{label}: {detail}")
        print(f"  FAIL  {label}" + (f"  <- {detail}" if detail else ""))


def get(path, **params):
    url = BASE + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    req = urllib.request.Request(url)
    with urllib.request.urlopen(req, timeout=25) as r:
        return json.load(r)


def total_of(resp):
    d = resp.get("data") or {}
    return d.get("total", 0)


def rows_of(resp):
    d = resp.get("data") or {}
    return d.get("records") or d.get("list") or []


ASSET_BASE = "http://localhost:8002"


def agents_of_ip(ip):
    """去资产服务查「此刻持有该 IP 的终端」。用于核实 IP 筛选的第二条命中路径。

    为什么要真去查：alert.ip_address 是入库那一刻的快照，终端的**当前** IP 只在
    资产库。把「有 agentId 就算命中」当成通过条件等于恒真，测不出任何错误。
    """
    try:
        url = ASSET_BASE + "/api/v1/assets/internal/agents/by-ip?" + urllib.parse.urlencode({"ip": ip})
        with urllib.request.urlopen(urllib.request.Request(url), timeout=20) as r:
            resp = json.load(r)
        data = resp.get("data") or []
        # 注意返回结构是 List<String>（纯 agentId），不是对象数组。
        # 按 x.get("agentId") 解析会拿到 None 集合，反查永远"没找到"，
        # 于是每个走②的行都被判成"对不上"——看起来像缺陷，其实是解析错。
        return {x for x in data if isinstance(x, str) and x}
    except Exception as e:
        print(f"  [!] 反查 {ip} 所属终端失败：{e}")
        return set()


def main():
    print("=" * 70)
    print("1. 收集界面上真实可见的 IP 取值")
    print("=" * 70)
    full = get("/api/v1/alerts", page=1, size=200)
    rows = rows_of(full)
    check(len(rows) > 0, "列表有数据", f"本页 {len(rows)} 条")
    if not rows:
        return 1

    visible_ips = {}
    for r in rows:
        ip = r.get("ipAddress")
        if ip:
            visible_ips[ip] = visible_ips.get(ip, 0) + 1
    print(f"  界面上出现的 IP（前 5，仅统计本页 {len(rows)} 条，不是全量分布）：")
    for k, v in sorted(visible_ips.items(), key=lambda x: -x[1])[:5]:
        print(f"    {k}  x{v}")
    check(len(visible_ips) > 0, "列表里确实显示了 IP（这是用户看到的）")

    print()
    print("=" * 70)
    print("2. 用界面上看到的每个 IP 去筛，必须能筛到")
    print("=" * 70)
    total_all = total_of(full)
    print(f"  全量 total={total_all}")
    for ip, seen in sorted(visible_ips.items(), key=lambda x: -x[1]):
        resp = get("/api/v1/alerts", page=1, size=50, ipAddress=ip)
        t = total_of(resp)
        rs = rows_of(resp)
        # 核心断言：界面上看得到，筛就必须筛得到
        check(t > 0, f"按 ipAddress={ip} 能筛到（界面可见 {seen} 条）", f"total={t}")
        if t > 0:
            # 结果行必须真的与这个 IP 相关，不能是"筛出全部"这种假通过。
            #
            # 判定口径是「或」，不是「必须字面含」：IP 筛选有两条命中路径，
            #   ① alert.ip_address LIKE 该值（告警入库那一刻记的 IP）
            #   ② agent_id IN 该 IP 当前所属终端（走资产库反查 resolveAgentsByIp）
            # ② 是刻意设计的：终端换过 IP（DHCP/换网段）后，按新 IP 搜必须能
            # 翻出这台机器的历史告警，否则运维查"这台机器现在这个 IP"会一条没有。
            # 所以"每行字面含该 IP"会把②判成错——本机 AGENT-C5A18802691D425F
            # 资产库当前 IP 就是 192.168.0.107、告警表里只有 1 条该 IP，
            # 按字面判定报 49 行"不含"，而它们恰恰是②该返回的。
            #
            # 但不能简单放宽成"有 agentId 就算"，那等于永远为真（假通过）。
            # 必须逐行确认它走的是②且②成立：去资产库查该终端此刻的 IP 是不是这个值。
            owners = agents_of_ip(ip)
            bad = []
            for r in rs:
                if ip in (r.get("ipAddress") or ""):
                    continue          # ① 成立
                if (r.get("agentId") or "") in owners:
                    continue          # ② 成立
                bad.append(r)
            check(len(bad) == 0,
                  f"ipAddress={ip} 的结果每一行都能对上（字面命中或该终端当前持有该 IP）",
                  f"{len(bad)} 行对不上，涉及终端 "
                  f"{sorted({x.get('agentId') for x in bad})[:3]}")
            check(t <= total_all, f"ipAddress={ip} 的条数不超过全量")

    print()
    print("=" * 70)
    print("3. 网段片段也要能筛（运维常只记得网段）")
    print("=" * 70)
    # 取一个真实 IP 的前三段做网段测试
    sample_ip = max(visible_ips.items(), key=lambda x: x[1])[0]
    seg = ".".join(sample_ip.split(".")[:3]) + "."
    resp = get("/api/v1/alerts", page=1, size=50, ipAddress=seg)
    t = total_of(resp)
    check(t > 0, f"按网段 {seg} 能筛到", f"total={t}")
    check(t >= visible_ips.get(sample_ip, 0),
          f"网段 {seg} 的条数不少于单个 IP 的条数",
          f"网段={t} 单IP={visible_ips.get(sample_ip,0)}")

    print()
    print("=" * 70)
    print("4. 不存在的 IP 必须返回 0（不能退化成筛出全部）")
    print("=" * 70)
    resp = get("/api/v1/alerts", page=1, size=50, ipAddress="203.0.113.199")
    t = total_of(resp)
    check(t == 0, "不存在的 IP 筛出 0 条", f"total={t}（应 0）")

    print()
    print("=" * 70)
    print("5. IP + 其他条件必须是交集")
    print("=" * 70)
    lv = None
    for r in rows:
        if r.get("level") and r.get("ipAddress") == sample_ip:
            lv = r.get("level")
            break
    if lv:
        resp = get("/api/v1/alerts", page=1, size=50, ipAddress=sample_ip, level=lv)
        t = total_of(resp)
        single = total_of(get("/api/v1/alerts", page=1, size=1, ipAddress=sample_ip))
        check(t <= single, f"IP+等级 是交集（{t} <= {single}）")
        bad = [r for r in rows_of(resp)
               if r.get("level") != lv or sample_ip not in (r.get("ipAddress") or "")]
        check(len(bad) == 0, "交集结果同时满足两个条件", f"{len(bad)} 行不满足")
    else:
        print("  跳过（样本里没有同时具备 IP 与等级的告警）")

    print()
    print("=" * 70)
    print(f"通过 {PASS} 项，失败 {FAIL} 项")
    if FAILURES:
        print("\n失败明细：")
        for f in FAILURES:
            print("  - " + f)
    return 0 if FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
