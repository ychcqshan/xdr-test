"""探测 qwen 系模型在 tool-calling 下的 token 消耗与截断行为。

不打印密钥；只打印 finish_reason / usage / 正文长度，用于确定 max_tokens 取值。
"""
import json
import sys
import time
import urllib.request

rows = [l.rstrip("\n") for l in open(".tmp_llmcfg.txt", encoding="utf-8") if l.strip()]
f = rows[0].split("\t")
base, model, key = f[0], f[1], f[6]
url = base.rstrip("/") + "/chat/completions"

TOOLS = [
    {"type": "function", "function": {
        "name": "asset.profile",
        "description": "指定终端的属性与各类资产数量",
        "parameters": {"type": "object", "properties": {
            "agentId": {"type": "string", "description": "终端 agentId"}}},
    }},
    {"type": "function", "function": {
        "name": "alert.search",
        "description": "按终端、等级、状态检索告警明细",
        "parameters": {"type": "object", "properties": {
            "agentId": {"type": "string"},
            "level": {"type": "string", "enum": ["CRITICAL", "HIGH", "MEDIUM", "LOW"]}}},
    }},
]

SYS = ("你是 XDR 终端安全平台的分析助手。先判断需要哪些数据，需要就调用工具，"
       "最多 3 轮；数据够了立刻给结论。任何数字只能来自工具结果。"
       "输出严格三节：**结论** / **关键发现** / **建议动作**，全文不超过 400 字。")


def one(max_tokens, with_tools=True, user="看一下 AGENT-C5A18802691D425F 这台机器的情况",
        label=""):
    body = {"model": model, "temperature": 0.2, "max_tokens": max_tokens, "stream": False,
            "messages": [{"role": "system", "content": SYS},
                         {"role": "user", "content": user}]}
    if with_tools:
        body["tools"] = TOOLS
        body["tool_choice"] = "auto"
    req = urllib.request.Request(url, data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json",
                                          "Authorization": "Bearer " + key})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=90) as r:
            d = json.loads(r.read())
    except Exception as e:
        print("%-28s ERROR %s" % (label, e))
        return
    ms = int((time.time() - t0) * 1000)
    ch = (d.get("choices") or [{}])[0]
    msg = ch.get("message") or {}
    content = msg.get("content") or ""
    calls = msg.get("tool_calls") or []
    u = d.get("usage") or {}
    det = (u.get("completion_tokens_details") or {})
    print("%-28s %5dms finish=%-8s content=%4d chars calls=%d prompt=%s completion=%s reasoning=%s"
          % (label, ms, ch.get("finish_reason"), len(content), len(calls),
             u.get("prompt_tokens"), u.get("completion_tokens"), det.get("reasoning_tokens")))
    if content and not calls:
        print("      head: %r" % content[:70].replace("\n", " "))


if __name__ == "__main__":
    print("model=%s" % model)
    for n in (400, 800, 1600, 3000):
        one(n, True, label="tools max_tokens=%d" % n)
    # 收敛轮：不给工具，要求直接给三节正文
    for n in (800, 1600, 3000):
        one(n, False, user="基于这些数据直接给结论：该终端进程 477 个、端口 393 个、"
                          "告警 233 条待处置、终端已离线。",
            label="no-tools max_tokens=%d" % n)
