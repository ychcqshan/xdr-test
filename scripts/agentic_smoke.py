"""智能问答 agent 模式本地冒烟：真实模型，多问题，打印取数轨迹与正文。

用法：
  python scripts/agentic_smoke.py                     # 跑默认问题集
  python scripts/agentic_smoke.py "自定义问题"          # 跑单个问题
  AGENT_ID=AGENT-xxx python scripts/agentic_smoke.py   # 指定绑定终端
"""
import json
import os
import sys
import time
import urllib.request

BASE = os.environ.get("INSIGHT_BASE", "http://127.0.0.1:8008/api/v1/insight")
USER = os.environ.get("INSIGHT_USER", "local-admin")
AGENT_ID = os.environ.get("AGENT_ID", "")

DEFAULT_QUESTIONS = [
    "AGENT-85CE3753B4484CDD 这台终端现在什么情况？把属性、进程和网络连接都看一遍",
    "它有可疑的外联域名吗",
    "这台机器上有没有异常的计划任务或自启动项",
]


def call(path, method="GET", body=None, timeout=180):
    req = urllib.request.Request(
        BASE + path,
        data=None if body is None else json.dumps(body).encode(),
        method=method,
        headers={"Content-Type": "application/json", "X-User-Id": USER,
                 "X-User-Role": "ADMIN", "X-User-Name": "smoke"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def new_session(bound_id=""):
    body = {}
    if bound_id:
        body = {"boundType": "agent", "boundId": bound_id, "boundLabel": bound_id}
    d = call("/chat/sessions", "POST", body)
    return d["data"]["id"]


def ask(sid, q, mode="auto"):
    t0 = time.time()
    d = call("/chat/sessions/%s/messages" % sid, "POST", {"content": q, "mode": mode})
    m = d["data"]["message"]
    cost = time.time() - t0
    print("\n" + "=" * 78)
    print("问:", q)
    print("-" * 78)
    print("mode=%s conf=%s intent=%s model=%s dur=%sms wall=%.1fs fallback=%s"
          % (m.get("mode"), m.get("confidence"), m.get("intent"), m.get("llmModel"),
             m.get("durationMs"), cost, m.get("llmFallback")))
    print("结论:", m.get("content"))
    steps = m.get("steps") or []
    print("取数轨迹 %d 步:" % len(steps))
    for s in steps:
        print("  %2d. %-46s %-7s hits=%-5s %sms"
              % (s.get("seq"), (s.get("label") or "")[:46], s.get("status"),
                 s.get("hits"), s.get("costMs")))
    ev = m.get("evidence") or []
    print("依据 %d 条:" % len(ev))
    for e in ev:
        print("  [%s] %s | %s" % (e.get("status"), e.get("title"), (e.get("detail") or "")[:80]))
    acts = m.get("actions") or []
    print("动作 %d 个:" % len(acts))
    for a in acts:
        print("  %s %s (%s)" % (a.get("type"), a.get("label"), a.get("risk")))
    print("--- 正文 ---")
    print(m.get("answer") or "")
    return m


def main():
    qs = [sys.argv[1]] if len(sys.argv) > 1 else DEFAULT_QUESTIONS
    sid = new_session(AGENT_ID)
    print("session:", sid, "bound:", AGENT_ID or "-")
    for q in qs:
        ask(sid, q)


if __name__ == "__main__":
    main()
