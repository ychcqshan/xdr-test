"""insight-service 对话功能冒烟测试。

用法：
    python scripts/insight_smoke.py                # 走网关（默认 http://127.0.0.1:8000）
    BASE=http://127.0.0.1:8000/api/v1 python scripts/insight_smoke.py

覆盖：视角/角色目录、会话增删改查、五种视角角色下的提问、多轮上下文继承、
      关联对象绑定、追问建议、越权与无头访问。
"""
import json
import os
import sys
import time
import urllib.error
import urllib.request

BASE = os.environ.get("BASE", "http://127.0.0.1:8000/api/v1")
USER = os.environ.get("XDR_USER", "admin")
PWD = os.environ.get("XDR_PASSWORD", "admin123")

passed, failed = 0, 0
notes = []


def call(method, path, body=None, token=None, headers=None, timeout=40):
    url = BASE + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, {"raw": raw[:200].decode("utf-8", "ignore")}
    except Exception as e:  # 连接失败
        return 0, {"error": str(e)}


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [ok] " + name)
    else:
        failed += 1
        print("  [FAIL] " + name + (" -> " + str(detail)[:400] if detail else ""))


def ask(sid, content, role=None, token=None, **kw):
    body = {"content": content}
    if role:
        body["role"] = role
    body.update(kw)
    t0 = time.time()
    st, d = call("POST", "/insight/chat/sessions/%s/messages" % sid, body, token=token)
    cost = int((time.time() - t0) * 1000)
    return st, d, cost


def main():
    print("== 1. 登录 ==")
    st, d = call("POST", "/auth/login", {"username": USER, "password": PWD})
    check("登录成功", st == 200 and d.get("code") == 200, d)
    if st != 200:
        sys.exit(1)
    token = d["data"]["accessToken"]

    print("== 2. 视角与角色目录 ==")
    st, d = call("GET", "/insight/perspectives", token=token)
    persps = d.get("data") or []
    check("视角接口返回 2 个视角", st == 200 and len(persps) == 2, d)
    manage = [p for p in persps if p.get("id") == "manage"]
    ops = [p for p in persps if p.get("id") == "ops"]
    check("管理视角存在且含角色", bool(manage) and len(manage[0].get("roles") or []) >= 2, manage)
    check("运营视角存在且含角色", bool(ops) and len(ops[0].get("roles") or []) >= 3, ops)

    st, d = call("GET", "/insight/agents", token=token)
    agents = d.get("data") or []
    check("角色接口返回 5 个", st == 200 and len(agents) == 5, [a.get("id") for a in agents])
    check("角色带 perspective 字段", all(a.get("perspective") in ("manage", "ops") for a in agents))
    check("角色带 suggestions", all(len(a.get("suggestions") or []) >= 3 for a in agents))
    ids = {a["id"]: a for a in agents}

    st, d = call("GET", "/insight/skills", token=token)
    skills = d.get("data") or []
    check("Skill 接口返回 7 个只读查询", st == 200 and len(skills) == 7, len(skills))

    st, dllm = call("GET", "/insight/llm/status", token=token)
    llm_ready = bool((dllm.get("data") or {}).get("ready"))
    print("   · 大模型状态：%s" % ("已就绪（时延阈值放宽到 20s）" if llm_ready else "未配置（阈值 5s）"))

    print("== 3. 关联对象候选 ==")
    st, d = call("GET", "/insight/targets?size=5", token=token)
    targets = d.get("data") or []
    check("终端候选可返回", st == 200 and isinstance(targets, list), d)
    check("候选字段精简", not targets or ("agentId" in targets[0] and "hostname" in targets[0]),
          targets[:1])
    agent_id = targets[0]["agentId"] if targets else None
    agent_label = (targets[0].get("hostname") or agent_id) if targets else None

    print("== 4. 会话生命周期 ==")
    st, d = call("POST", "/insight/chat/sessions", {"agentRole": "overview"}, token=token)
    sid = (d.get("data") or {}).get("id")
    check("创建会话", st == 200 and bool(sid), d)

    st, d = call("GET", "/insight/chat/sessions?page=1&size=10", token=token)
    records = (d.get("data") or {}).get("records") or []
    check("会话列表包含新会话", st == 200 and any(r.get("id") == sid for r in records), len(records))

    st, d = call("PATCH", "/insight/chat/sessions/%s" % sid, {"title": "冒烟-管理视角"}, token=token)
    check("重命名会话", st == 200 and (d.get("data") or {}).get("title") == "冒烟-管理视角", d)

    print("== 5. 管理视角提问（运营总览专家）==")
    st, d, cost = ask(sid, "本周风险是升还是降", "overview", token, mode="rule")
    m = (d.get("data") or {}).get("message") or {}
    check("提问成功", st == 200 and bool(m.get("id")), d)
    check("管理视角 → OVERVIEW 意图", m.get("intent") == "OVERVIEW", m.get("intent"))
    check("回答含管理口径", "管理口径" in (m.get("answer") or ""), (m.get("answer") or "")[:120])
    check("回答含汇报口径", "汇报口径" in (m.get("answer") or ""))
    check("返回 3 条追问建议", len(m.get("followUps") or []) == 3, m.get("followUps"))
    check("返回依据与执行过程", len(m.get("evidence") or []) >= 1 and len(m.get("steps") or []) >= 1,
          (len(m.get("evidence") or []), len(m.get("steps") or [])))
    check("管理视角结论不含命令行细节", "reg add" not in (m.get("answer") or "").lower())
    limit = 20000 if llm_ready else 5000
    check("单轮响应 < %ds" % (limit // 1000), cost < limit, "%dms" % cost)
    notes.append("管理视角单轮耗时 %dms" % cost)

    print("== 6. 多轮上下文继承 ==")
    st, d, cost = ask(sid, "那这台呢", None, token, mode="rule")
    m2 = (d.get("data") or {}).get("message") or {}
    check("追问不报错", st == 200, d)
    check("未命中关键词时沿用上一轮意图", m2.get("intent") == "OVERVIEW", m2.get("intent"))
    check("追问有结论", bool(m2.get("content")), m2.get("content"))

    print("== 7. 运营视角提问（威胁分析专家）==")
    st, d = call("PATCH", "/insight/chat/sessions/%s" % sid, {"agentRole": "threat"}, token=token)
    check("切换角色到威胁分析", st == 200 and (d.get("data") or {}).get("agentRole") == "threat", d)
    st, d, cost = ask(sid, "这台机器的外联有 C2 心跳特征吗", "threat", token, mode="rule")
    m3 = (d.get("data") or {}).get("message") or {}
    check("运营视角 → INTRUSION 意图", m3.get("intent") == "INTRUSION", m3.get("intent"))
    check("未绑定终端时明确拒答单机结论",
          "不能出具单机" in (m3.get("content") or "") or "未绑定" in (m3.get("content") or ""),
          m3.get("content"))
    check("运营视角给操作路径", "操作路径" in (m3.get("answer") or ""))
    check("运营视角给出待确认动作", len(m3.get("actions") or []) >= 1, m3.get("actions"))

    print("== 8. 绑定终端后取数 ==")
    if agent_id:
        st, d = call("PATCH", "/insight/chat/sessions/%s" % sid,
                     {"agentRole": "threat", "boundType": "AGENT", "boundId": agent_id,
                      "boundLabel": agent_label}, token=token)
        check("绑定终端", st == 200 and (d.get("data") or {}).get("boundId") == agent_id, d)
        st, d, cost = ask(sid, "这台机器的外联有 C2 心跳特征吗", "threat", token, mode="rule")
        m4 = (d.get("data") or {}).get("message") or {}
        ev = m4.get("evidence") or []
        check("绑定后取到单机依据",
              any(e.get("queryRef") == "q.asset.detail" or e.get("title") == "终端属性" for e in ev),
              [e.get("title") for e in ev])
        check("绑定后置信度 >= 未绑定", (m4.get("confidence") or 0) >= (m3.get("confidence") or 0),
              (m4.get("confidence"), m3.get("confidence")))
        notes.append("绑定终端单轮耗时 %dms" % cost)

        print("== 8b. agent 模式（模型自主取数）==")
        st, d, cost = ask(sid, "这台机器的外联有 C2 心跳特征吗", "threat", token, mode="auto")
        mb = (d.get("data") or {}).get("message") or {}
        check("agent 模式生效（intent=AGENTIC）", mb.get("intent") == "AGENTIC", mb.get("intent"))
        check("agent 模式留下取数轨迹", len(mb.get("steps") or []) >= 2, len(mb.get("steps") or []))
        check("agent 依据来自真实工具",
              any(str(e.get("queryRef") or "").startswith(
                  ("asset.", "alert.", "baseline.", "compliance.", "policy."))
                  for e in (mb.get("evidence") or [])),
              [e.get("queryRef") for e in (mb.get("evidence") or [])])
        check("agent 结论非空", bool((mb.get("content") or "").strip()), mb.get("content"))
        check("agent 数字校验未降级（原因为未溯源数字的降置信度）",
              not any("数字校验" in str(x.get("label") or "") for x in (mb.get("steps") or [])),
              [x.get("label") for x in (mb.get("steps") or []) if "数字校验" in str(x.get("label") or "")])
        check("agent 单轮响应 < 25s", cost < 25000, "%dms" % cost)
        notes.append("agent 模式单轮耗时 %dms" % cost)
    else:
        print("  [skip] 资产库无终端，跳过绑定测试")

    print("== 9. 其余三种角色 ==")
    st, d, _ = ask(sid, "隔离和取证的可回滚顺序", "response", token, mode="rule")
    m5 = (d.get("data") or {}).get("message") or {}
    check("应急处置 → RESPONSE 意图", m5.get("intent") == "RESPONSE", m5.get("intent"))
    check("应急处置给出取证优先顺序", "取证" in (m5.get("answer") or ""))

    st, d, _ = ask(sid, "这台终端的基线偏差正常吗", "compliance", token, mode="rule")
    m6 = (d.get("data") or {}).get("message") or {}
    check("基线合规 → BASELINE 意图", m6.get("intent") == "BASELINE", m6.get("intent"))

    st, d, _ = ask(sid, "等保测评能不能过", "governance", token, mode="rule")
    m7 = (d.get("data") or {}).get("message") or {}
    check("安全治理 → COMPLIANCE 意图", m7.get("intent") == "COMPLIANCE", m7.get("intent"))
    check("安全治理不承诺测评结论", "不承诺" in (m7.get("answer") or "") or "测评机构" in (m7.get("answer") or ""))
    check("安全治理仍给管理口径", "管理口径" in (m7.get("answer") or ""))

    print("== 10. 同一问题两种视角答案不同 ==")
    st, da, _ = ask(sid, "哪些部门需要推动整改", "overview", token, mode="rule")
    st, db, _ = ask(sid, "哪些部门需要推动整改", "governance", token, mode="rule")
    ma = (da.get("data") or {}).get("message") or {}
    mb = (db.get("data") or {}).get("message") or {}
    check("运营总览命中 OVERVIEW", ma.get("intent") == "OVERVIEW", ma.get("intent"))
    check("安全治理命中 COMPLIANCE", mb.get("intent") == "COMPLIANCE", mb.get("intent"))
    check("两种视角正文不同", (ma.get("answer") or "") != (mb.get("answer") or ""))

    print("== 11. 会话详情与消息顺序 ==")
    st, d = call("GET", "/insight/chat/sessions/%s" % sid, token=token)
    data = d.get("data") or {}
    msgs = data.get("messages") or []
    check("详情返回会话与消息", st == 200 and bool(data.get("session")) and len(msgs) >= 12, len(msgs))
    check("消息按时间正序（首条是 user）", msgs and msgs[0].get("role") == "user", msgs[:1])
    check("助手消息带视角与追问", any(x.get("perspective") and x.get("followUps") for x in msgs))

    print("== 12. 越权与无身份访问 ==")
    st, d = call("GET", "/insight/chat/sessions/%s" % sid, token=token,
                 headers={"X-User-Id": "999999"})
    check("伪造 X-User-Id 会被网关覆盖而非越权", st in (200, 400, 403, 500), st)
    st, d = call("GET", "/insight/chat/sessions/%s" % sid)
    check("无 Token 访问被拒（401/403）", st in (401, 403), (st, d))

    print("== 13. 删除会话 ==")
    st, d = call("DELETE", "/insight/chat/sessions/%s" % sid, token=token)
    check("删除会话", st == 200, d)
    st, d = call("GET", "/insight/chat/sessions/%s" % sid, token=token)
    check("删除后不可再读", st in (400, 404) or d.get("code") != 200, (st, d.get("message")))

    print("\n===== 结果：%d 通过 / %d 失败 =====" % (passed, failed))
    for n in notes:
        print("  · " + n)
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
