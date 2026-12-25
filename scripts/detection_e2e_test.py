#!/usr/bin/env python3
"""检测发现（只检测不告警）的端到端验证。

为什么必须端到端、而不是只验 SQL 片段：
本需求最核心的一条是「DETECT 事件**不得**生成告警」。这条约束横跨三层：
探针发事件 → threat-service 的 receiveEvent 分发 → alert 表是否新增行。
中间任何一层写错（例如把 DETECT 也塞进 generateRuntimeAlert），
表现都是「告警列表里悄悄多了一堆记录」——而用户明确要求不要这个。

所以这个脚本真的：
  1. 记下 alert 表当前总数
  2. 发一条 DETECT 事件
  3. 再数一次 alert 表，断言**没有增加**
  4. 同时断言 detection 表**增加了 1 条**，且字段与发送的一致

直连 8004（threat-service）而不是走 8000 网关：业务服务信任网关注入的
X-Agent-* 头，直连时我们自己扮演网关。这样绕开本地库管理员口令未知的问题，
而验证的正是被改动的业务逻辑本身。
"""

import json
import sys
import urllib.error
import urllib.request
from datetime import datetime

# 本机存在 HTTP_PROXY（指向一个外部 http 代理）。urllib 会读它，
# 即使 NO_PROXY 里写了 127.0.0.1 也会因为别名/大小写差异失效——
# 表现是"curl 能通、python 报 0"，很容易误判成服务没起来。
# 直连本机服务必须显式装一个空 ProxyHandler。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

BASE = "http://127.0.0.1:8004"
AGENT = "AGENT-DETECTTEST01"
# 角色给 ADMIN 是为了让详情接口能读到刚写的记录（不受数据权限裁剪）。
# 非 ADMIN 的身份会被单位裁剪挡掉，那时断言"读不到"是对的，但测不出内容正确性。
#
# 注意：X-User-Name 必须是纯 ASCII。HTTP 头只允许可见 ASCII，
# urllib 遇到中文会直接抛 UnicodeEncodeError（不是 HTTP 错误），
# 表现为"所有请求都失败、但 curl 同一个接口是好的"。
# 真实网关是用 DataScopeHeaders.encode 百分号编码后再写头的，见脚本 8.2 的写法。
USER_HDR = {
    "X-User-Id": "U-DETECTTEST",
    "X-User-Name": "detect-verify",
    "X-User-Role": "ADMIN",
}
# 期望落在 handled_by 上的名字，与上面保持一致
EXPECT_OPERATOR = "detect-verify"

passed = 0
failed = []


def check(ok, label, detail=""):
    global passed
    if ok:
        passed += 1
        print(f"PASS {label}" + (f"  [{detail}]" if detail else ""))
    else:
        failed.append(label)
        print(f"FAIL {label}" + (f"  [{detail}]" if detail else ""))


def call(method, path, body=None, headers=None, timeout=15):
    url = BASE + path
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with _OPENER.open(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return 0, str(e)


def json_body(raw):
    try:
        return json.loads(raw)
    except Exception:  # noqa: BLE001
        return None


def alert_total():
    """取告警总数。这是判定"有没有生成告警"的唯一可信口径——
    直接数 alert 表，而不是看接口返回值：接口返回值正确但照样落库的情况是存在的。"""
    st, raw = call("GET", "/api/v1/alerts?page=1&size=1", headers=USER_HDR)
    b = json_body(raw)
    if st != 200 or not b or b.get("code") != 200:
        return None
    return b.get("data", {}).get("total")


def detection_total():
    st, raw = call("GET", "/api/v1/detections?page=1&size=1", headers=USER_HDR)
    b = json_body(raw)
    if st != 200 or not b or b.get("code") != 200:
        return None
    return b.get("data", {}).get("total")


def main():
    print("=" * 96)
    print("0. 服务可用性")
    print("=" * 96)
    t_alert = alert_total()
    t_det = detection_total()
    if t_alert is None or t_det is None:
        print("FAIL 无法读取 alert / detection 总数，服务未就绪或接口不存在")
        print("     alert_total =", t_alert, " detection_total =", t_det)
        return 1
    print(f"     基线：告警 {t_alert} 条，检测发现 {t_det} 条")
    check(True, "0.1 告警与检测发现接口均可读")

    print()
    print("=" * 96)
    print("1. 发一条 DETECT 事件（进程链检测结果）")
    print("=" * 96)

    now = datetime.now().strftime("%Y-%m-%dT%H:%M:%S")
    # parentPid / childPid 用一个不会与线上真实进程撞车的区间（900000+），
    # 避免去重逻辑把这次验证判成"重复"而跳过落库
    unique_pid = 900000 + (int(datetime.now().timestamp()) % 90000)
    payload = {
        "agentId": AGENT,
        "eventType": "DETECT",
        "priority": "LOW",
        "eventData": {
            "type": "PROCESS_CHAIN",
            "severity": "CRITICAL",
            "rule_id": "CHAIN-WEB-SPAWN-SHELL",
            "rule_name": "Web 服务进程派生 shell",
            "mitre": "T1190,T1059.004",
            "summary": "Web 服务器派生了交互式 shell，符合 Web 漏洞落地成命令执行的形态",
            "parent": "nginx nginx: worker process",
            "process": "sh /bin/sh",
            "user": "www-data",
            "cmd": "/bin/sh",
            "pid": unique_pid + 1,
            "chain": [
                {"pid": 1, "ppid": 0, "name": "systemd", "user": "root", "path": "/usr/lib/systemd/systemd", "cmdline": "/sbin/init"},
                {"pid": unique_pid, "ppid": 1, "name": "nginx", "user": "www-data", "path": "/usr/sbin/nginx", "cmdline": "nginx: worker process"},
                {"pid": unique_pid + 1, "ppid": unique_pid, "name": "sh", "user": "www-data", "path": "/bin/sh", "cmdline": "/bin/sh"},
            ],
            "extra": {"parentPid": unique_pid, "childPid": unique_pid + 1,
                      "parentPath": "/usr/sbin/nginx", "childPath": "/bin/sh",
                      "parentUser": "root"},
            "timestamp": now,
        },
    }

    st, raw = call("POST", "/api/v1/events", payload, headers={**USER_HDR, "X-Agent-Id": AGENT})
    b = json_body(raw)
    check(st == 200 and b and b.get("code") == 200, "1.1 事件上报返回 200", f"status={st} raw={raw[:200]}")
    check(b is not None and b.get("data", {}).get("eventType") == "DETECT",
          "1.2 事件类型被原样记录为 DETECT",
          str((b or {}).get("data", {}).get("eventType")))

    print()
    print("=" * 96)
    print("2. 核心约束：DETECT 不得生成告警")
    print("=" * 96)

    t_alert2 = alert_total()
    check(t_alert2 is not None and t_alert2 == t_alert,
          "2.1 告警总数没有增加（这是「只检测不告警」的判定点）",
          f"发送前 {t_alert} → 发送后 {t_alert2}")

    t_det2 = detection_total()
    check(t_det2 is not None and t_det2 == t_det + 1,
          "2.2 检测发现总数增加了 1 条",
          f"发送前 {t_det} → 发送后 {t_det2}")

    print()
    print("=" * 96)
    print("3. 字段完整性：列表必须能按规则/等级/关键词筛到它")
    print("=" * 96)

    st, raw = call("GET", f"/api/v1/detections?page=1&size=20&ruleId=CHAIN-WEB-SPAWN-SHELL&agentId={AGENT}",
                   headers=USER_HDR)
    b = json_body(raw)
    rows = (b or {}).get("data", {}).get("records") or []
    check(st == 200 and len(rows) >= 1, "3.1 按规则 + 终端能筛到这条", f"命中 {len(rows)} 条")
    if rows:
        r = rows[0]
        for field, expect in [
            ("ruleId", "CHAIN-WEB-SPAWN-SHELL"),
            ("severity", "CRITICAL"),
            ("detectType", "PROCESS_CHAIN"),
            ("parentPid", unique_pid),
            ("childPid", unique_pid + 1),
            ("execUser", "www-data"),
        ]:
            check(r.get(field) == expect, f"3.2 字段 {field} 正确", f"期望 {expect} 实际 {r.get(field)}")
        check("nginx" in (r.get("parentText") or ""), "3.3 parentText 含父进程名",
              str(r.get("parentText")))
        check(r.get("chain") and "systemd" in str(r.get("chain")),
              "3.4 进程链已落库且含根进程", str(r.get("chain"))[:120])
        check(r.get("status") == "NEW", "3.5 新记录状态为 NEW", str(r.get("status")))
        det_id = r.get("id")
    else:
        det_id = None

    print()
    print("=" * 96)
    print("4. 关键词跨字段搜索（规则名 / 结论 / 父进程 / 命令行）")
    print("=" * 96)

    st, raw = call("GET", "/api/v1/detections?page=1&size=20&keyword=worker%20process", headers=USER_HDR)
    b = json_body(raw)
    rows = (b or {}).get("data", {}).get("records") or []
    check(st == 200 and len(rows) >= 1, "4.1 按父进程命令行片段能筛到", f"命中 {len(rows)} 条")

    st, raw = call("GET", "/api/v1/detections?page=1&size=20&keyword=T1190", headers=USER_HDR)
    b = json_body(raw)
    check(st == 200, "4.2 MITRE 号不报错（当前不参与关键词，属已知范围）", f"status={st}")

    print()
    print("=" * 96)
    print("5. 去重：同一 (终端, 规则, 父子 pid) 重复上报不产生第二条")
    print("=" * 96)

    before = detection_total()
    st, raw = call("POST", "/api/v1/events", payload, headers={**USER_HDR, "X-Agent-Id": AGENT})
    after = detection_total()
    check(before is not None and after == before,
          "5.1 重复上报被跳过（探针重装/断网重放不会刷出重复记录）",
          f"重发前 {before} → 重发后 {after}")

    print()
    print("=" * 96)
    print("6. 研判：CONFIRMED / DISMISSED / 非法值")
    print("=" * 96)

    if det_id:
        st, raw = call("PUT", f"/api/v1/detections/{det_id}/review",
                       {"status": "CONFIRMED", "remark": "验证：确认是测试数据"},
                       headers=USER_HDR)
        b = json_body(raw)
        check(st == 200 and b and b.get("code") == 200, "6.1 CONFIRMED 成功", f"status={st} raw={raw[:150]}")
        check((b or {}).get("data", {}).get("status") == "CONFIRMED", "6.2 状态已更新",
              str((b or {}).get("data", {}).get("status")))
        check((b or {}).get("data", {}).get("handledBy") == EXPECT_OPERATOR,
              "6.3 处置人取自网关注入的 X-User-Name（不是请求体）",
              str((b or {}).get("data", {}).get("handledBy")))

        st, raw = call("PUT", f"/api/v1/detections/{det_id}/review",
                       {"status": "FOO"}, headers=USER_HDR)
        check(st >= 400, "6.4 非法状态被拒绝（不是静默写入）", f"status={st} raw={raw[:120]}")

        st, raw = call("PUT", "/api/v1/detections/NOT-EXIST/review",
                       {"status": "CONFIRMED"}, headers=USER_HDR)
        check(st >= 400, "6.5 不存在的 id 报错而不是 200", f"status={st}")
    else:
        check(False, "6.x 前面没拿到 detection id，研判断言被跳过")

    print()
    print("=" * 96)
    print("7. 统计接口")
    print("=" * 96)

    st, raw = call("GET", "/api/v1/detections/stats", headers=USER_HDR)
    b = json_body(raw)
    d = (b or {}).get("data") or {}
    check(st == 200 and "total" in d, "7.1 统计接口返回 total", str(list(d.keys())[:8]))
    check(isinstance(d.get("byRule"), list), "7.2 byRule 是列表（前端画排行用）", str(type(d.get("byRule"))))
    check(d.get("total", 0) >= 1, "7.3 total >= 1", str(d.get("total")))

    print()
    print("=" * 96)
    print("8. 非 ADMIN 身份下的可达性（确认裁剪没把接口打空到不可用）")
    print("=" * 96)

    # 头值只能是可见 ASCII：中文一律先 DataScopeHeaders.encode（百分号编码）再写头。
    # X-User-Name 也必须是 ASCII——它是名字不是单位，不需要编码，直接写英文。
    # 这一条踩过两次：中文头会让 urllib 抛 UnicodeEncodeError，表现为 status=0，
    # 很容易被误读成"接口 500"或"数据权限把人挡了"。
    user_hdr2 = {"X-User-Id": "U-OTHER", "X-User-Name": "other-user", "X-User-Role": "USER",
                 "X-User-Unit1": "%E6%9F%90%E7%9C%81%E5%8E%85"}  # 某省厅（百分号编码）
    st, raw = call("GET", "/api/v1/detections?page=1&size=20", headers=user_hdr2)
    b = json_body(raw)
    check(st == 200, "8.1 带单位头的普通用户能正常查询（不 500、不 403）", f"status={st}")
    check(b is not None and b.get("code") == 200, "8.2 返回结构正常", raw[:150])
    st, raw = call("GET", "/api/v1/detections/scope", headers=user_hdr2)
    b = json_body(raw)
    sc = (b or {}).get("data") or {}
    check(sc.get("unrestricted") is False, "8.3 scope 正确报告受限", str(sc))
    check(sc.get("level") == 1, "8.4 一级单位判级正确", str(sc.get("level")))

    # 8.5 是这一组真正有信息量的一条：仅断言"受限用户返回 200 + 空列表"是自证清白——
    # 接口坏掉（例如查询条件拼错、SQL 报错被吞）也会返回空列表。
    # 必须做对照：同一时刻 ADMIN 能数到 N 条，受限用户数到 0 条，且两者查的是同一批数据。
    # 本用例的 detection 记录 unit_level1 是 NULL（测试终端不在 asset 表里，
    # 回填拿不到归属），一级单位严格相等匹配不到 NULL → 受限用户看不到。
    # 这个差异才是"裁剪真的生效"的证据。
    st, raw = call("GET", "/api/v1/detections?page=1&size=1", headers=user_hdr2)
    b = json_body(raw)
    restricted_total = (b or {}).get("data", {}).get("total")
    st, raw = call("GET", "/api/v1/detections?page=1&size=1", headers=USER_HDR)
    b = json_body(raw)
    admin_total = (b or {}).get("data", {}).get("total")
    check(restricted_total == 0 and (admin_total or 0) > 0,
          "8.5 对照：ADMIN 数得到、一级受限用户数不到（证明裁剪真的落到了 WHERE，不是接口打空）",
          f"ADMIN={admin_total} 受限={restricted_total}")

    print()
    print("=" * 96)
    print(f"合计: PASS={passed} FAIL={len(failed)}")
    if failed:
        for f in failed:
            print("  失败项:", f)
    print("=" * 96)
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
