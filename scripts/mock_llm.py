"""Mock OpenAI 兼容服务：用来验证 agentic 多轮取数协议，不依赖真实大模型。

只做三件事：
1. 把收到的 tools / messages 结构记到日志，便于核对协议是否正确；
2. 按"有没有 tool 结果"决定是继续要数据还是给结论（模拟真实模型的多轮取数）；
3. 用 model=mock-lie 触发一次"编数字"，验证数字守卫能不能抓到。

用法：python scripts/mock_llm.py [--port 18080]
"""
import argparse
import json
import os
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOG = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".tmp_mock_llm.log")


def log(msg):
    with open(LOG, "a", encoding="utf-8") as f:
        f.write(msg + "\n")


def ok(content):
    return {"id": "mock-1", "object": "chat.completion", "model": "mock",
            "choices": [{"index": 0, "message": {"role": "assistant", "content": content},
                         "finish_reason": "stop"}]}


def call(name, args, cid):
    return {"id": "mock-1", "object": "chat.completion", "model": "mock",
            "choices": [{"index": 0,
                         "message": {"role": "assistant", "content": None,
                                     "tool_calls": [{"id": cid, "type": "function",
                                                     "function": {"name": name,
                                                                  "arguments": json.dumps(args, ensure_ascii=False)}}]},
                         "finish_reason": "tool_calls"}]}


def multi_call(pairs):
    calls = []
    for i, (name, args) in enumerate(pairs):
        calls.append({"id": "call_%d" % (i + 1), "type": "function",
                      "function": {"name": name, "arguments": json.dumps(args, ensure_ascii=False)}})
    return {"id": "mock-1", "object": "chat.completion", "model": "mock",
            "choices": [{"index": 0,
                         "message": {"role": "assistant", "content": None, "tool_calls": calls},
                         "finish_reason": "tool_calls"}]}


def numbers_in(text):
    return re.findall(r"\d+", text)


def build_answer(tool_msgs, lie):
    text = "\n".join(m.get("content") or "" for m in tool_msgs)
    nums = [n for n in numbers_in(text) if len(n) >= 1]
    pick = nums[:6] if nums else ["0"]
    a, b, c = (pick + ["0", "0", "0"])[:3]
    host = "该终端"
    m = re.search(r'"hostname":"([^"]+)"', text)
    if m:
        host = m.group(1)
    lie_word = "99999" if lie else a
    return f"""**结论**
{host} 的资产与告警已取到，进程 {lie_word} 项、端口 {b} 项，暂未发现高危告警。

**关键发现**
- 主机 {host} 在线，本轮共执行 {len(tool_msgs)} 次取数
- 进程数量 {a}，端口数量 {b}，软件数量 {c}
- 告警侧未取到针对该终端的严重级记录

**建议动作**
- 对该终端下发取证任务，核对计划任务与自启动项（低风险）
- 复核外联清单，如出现可疑 IP 再申请隔离（高风险）"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = json.loads(self.rfile.read(n) or b"{}")
        model = body.get("model", "")
        msgs = body.get("messages") or []
        tools = body.get("tools") or []
        tool_msgs = [m for m in msgs if m.get("role") == "tool"]

        log("--- request model=%s tools=%d roles=%s" % (
            model, len(tools), ",".join(m.get("role", "?") for m in msgs)))
        if tools:
            log("    tool names: %s" % ",".join(
                t.get("function", {}).get("name", "?") for t in tools))
        for m in tool_msgs:
            log("    tool result: %s" % (m.get("content") or "")[:220])

        # 第一轮：不知道是哪台机器，先检索
        if not tool_msgs:
            resp = call("asset.search", {"keyword": "", "size": 3}, "call_1")
        # 第二轮：拿到了 agentId，同一轮并行取画像 + 进程
        elif len(tool_msgs) == 1:
            aid = None
            try:
                data = json.loads(tool_msgs[0]["content"])
                items = data.get("data") or []
                if items:
                    aid = items[0].get("agentId")
            except Exception:
                pass
            if aid:
                resp = multi_call([
                    ("asset.profile", {"agentId": aid}),
                    ("asset.inventory", {"agentId": aid, "type": "PROCESS", "limit": 20}),
                ])
            else:
                resp = ok("**结论**\n没有检索到终端，无法判断。\n"
                          "**关键发现**\n- 资产检索返回空\n"
                          "**建议动作**\n- 先在资产页确认终端是否已上线（低风险）")
        else:
            resp = ok(build_answer(tool_msgs, lie="lie" in model))

        data = json.dumps(resp, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=18080)
    a = ap.parse_args()
    open(LOG, "w", encoding="utf-8").close()
    srv = ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
    print("mock llm on %d" % a.port, flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    sys.exit(main())
