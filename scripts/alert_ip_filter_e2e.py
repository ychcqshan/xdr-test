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
            # 结果行必须真的含这个 IP，不能是"筛出全部"这种假通过
            bad = [r for r in rs if ip not in (r.get("ipAddress") or "")]
            check(len(bad) == 0, f"ipAddress={ip} 的结果每一行都真的含该 IP",
                  f"{len(bad)} 行不含")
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
