"""大模型配置与「规则 + 模型」链路的端到端自检。

用法：
    python scripts/llm_smoke.py

思路：不依赖任何真实模型厂商 —— 脚本自己在本机 9099 起一个 OpenAI 兼容的 mock 服务，
把 insight-service 的配置指向它，于是可以稳定复现四种情况：
    good        正常改写（应生效，mode=hybrid）
    analysis    只追加研判（正文不动 + 多一节「模型研判」）
    bad_number  改写里凭空多一个数字（应被数字守卫拦下，回退规则原文）
    slow        超过配置超时（应回退，并写明"调用超时"）
另外验证：密钥掩码、写操作的管理员校验、关闭模型后回到 rule。

结束时会把配置置为「关闭」；mock 服务随之停止。
"""
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.environ.get("BASE", "http://127.0.0.1:8000/api/v1")
DIRECT = os.environ.get("INSIGHT_DIRECT", "http://127.0.0.1:8008/api/v1")
USER = os.environ.get("XDR_USER", "admin")
PWD = os.environ.get("XDR_PASSWORD", "admin123")
MOCK_PORT = int(os.environ.get("MOCK_PORT", "9099"))
MOCK_KEY = "test-key-" + "123456"

passed, failed = 0, 0
STATE = {"mode": "good", "hits": 0, "last_auth": "", "last_model": ""}
SESSIONS = []


# ==================== mock 模型服务 ====================


class MockHandler(BaseHTTPRequestHandler):
    def log_message(self, *args):  # 静音
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length).decode("utf-8", "ignore")
        STATE["hits"] += 1
        STATE["last_auth"] = self.headers.get("Authorization", "")
        try:
            body = json.loads(raw)
        except Exception:
            body = {}
        STATE["last_model"] = body.get("model", "")

        if STATE["last_auth"] != "Bearer " + MOCK_KEY:
            self._send(401, {"error": {"message": "invalid api key"}})
            return

        user_msg = ""
        for m in body.get("messages", []):
            if m.get("role") == "user":
                user_msg = m.get("content", "")

        if "只回复两个字" in user_msg:
            self._send(200, {"choices": [{"message": {"content": "正常"}}]})
            return

        mode = STATE["mode"]
        if mode == "slow":
            time.sleep(6)

        draft = extract_draft(user_msg)
        if mode in ("analysis",) or "只输出一节" in user_msg:
            text = "**模型研判**\n- 风险集中在待处置积压，建议先收敛误报再追加规则。"
        elif mode == "bad_number":
            text = "本段由模型改写。\n\n" + draft + "\n\n另外还有 9999 台终端已经失陷。"
        else:
            text = "本段由模型改写。\n\n" + draft
        self._send(200, {"choices": [{"message": {"content": text}}],
                         "usage": {"prompt_tokens": 100, "completion_tokens": 100}})

    def _send(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def extract_draft(user_prompt):
    """从提示词里取出【事实底稿】原文，mock 直接把它还回去 —— 相当于"只改措辞、不动事实" """
    m = re.search(r"【事实底稿】\n(.*?)\n\n【本次任务】", user_prompt, re.S)
    return m.group(1) if m else "底稿缺失"


def start_mock():
    srv = ThreadingHTTPServer(("127.0.0.1", MOCK_PORT), MockHandler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return srv


# ==================== HTTP 工具 ====================


def call(method, path, body=None, token=None, headers=None, timeout=60, base=None):
    url = (base or BASE) + path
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
            return e.code, {"raw": raw[:300].decode("utf-8", "ignore")}
    except Exception as e:
        return 0, {"error": str(e)}


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [ok] " + name)
    else:
        failed += 1
        print("  [FAIL] " + name + (" -> " + str(detail)[:400] if detail else ""))


def new_session(token, role="threat"):
    st, r = call("POST", "/insight/chat/sessions", {"agentRole": role, "title": "模型自检"}, token)
    sid = (r.get("data") or {}).get("id")
    if sid:
        SESSIONS.append(sid)
    return sid


def ask(token, sid, content, role="threat"):
    st, r = call("POST", "/insight/chat/sessions/%s/messages" % sid,
                 {"content": content, "role": role}, token, timeout=90)
    return (r.get("data") or {})


def main():
    print("== 启动 mock 模型服务 127.0.0.1:%d ==" % MOCK_PORT)
    srv = start_mock()
    try:
        st, r = call("POST", "/auth/login", {"username": USER, "password": PWD})
        token = ((r.get("data") or {}).get("accessToken")) if st == 200 else None
        check("登录成功", bool(token), r)
        if not token:
            return

        # ---------- 1. 初始状态 ----------
        print("\n== 1. 初始状态：未配置时问答必须是纯规则 ==")
        st, r = call("GET", "/insight/llm/config", token=token)
        cfg = r.get("data") or {}
        check("读取配置成功", st == 200 and cfg.get("enabled") is False, r)
        check("关闭状态下 ready=false（密钥齐也不生效）", cfg.get("ready") is False, cfg)
        st, r = call("GET", "/insight/llm/status", token=token)
        check("状态接口报 rule", (r.get("data") or {}).get("mode") == "rule", r)

        sid = new_session(token)
        d = ask(token, sid, "本周风险是升还是降", role="overview")
        msg = d.get("message") or {}
        check("未接模型时 mode=rule", msg.get("mode") == "rule", msg.get("mode"))
        check("未接模型时无模型署名", not msg.get("llmModel"), msg.get("llmModel"))
        rule_answer = msg.get("answer") or ""
        rule_conclusion = msg.get("content") or ""

        # ---------- 2. 写入配置（密钥掩码 + 管理员校验） ----------
        print("\n== 2. 保存配置：密钥只回掩码，写操作只认管理员 ==")
        payload = {
            "enabled": False,
            "baseUrl": "http://127.0.0.1:%d" % MOCK_PORT,
            "model": "mock-chat",
            "apiKey": MOCK_KEY,
            "scope": "wording",
            "temperature": 0.3,
            "maxTokens": 900,
            "timeoutMs": 15000,
        }
        st, r = call("PUT", "/insight/llm/config", payload, token)
        saved = r.get("data") or {}
        check("保存成功", st == 200 and saved.get("model") == "mock-chat", r)
        check("密钥不返回明文", MOCK_KEY not in json.dumps(saved), saved.get("apiKeyMasked"))
        check("密钥返回掩码", "****" in (saved.get("apiKeyMasked") or ""), saved.get("apiKeyMasked"))
        check("归一化地址含 /v1/chat/completions",
              (saved.get("endpoint") or "").endswith("/v1/chat/completions"), saved.get("endpoint"))

        st, r = call("PUT", "/insight/llm/config", {"enabled": True},
                     headers={"X-User-Id": "someone"}, base=DIRECT)
        # 直连 8008 时不带 X-User-Role，应被管理员校验拦住（全局异常处理器统一回 HTTP 400 + body code=403）
        check("非管理员写入被拒", (r.get("code") == 403) or st == 403, r)

        # ---------- 3. 连通测试 ----------
        print("\n== 3. 连通测试：正常 / 密钥错误 ==")
        st, r = call("POST", "/insight/llm/test", {}, token)
        t = r.get("data") or {}
        check("测试通过", t.get("ok") is True, t)
        check("测试返回耗时", (t.get("ms") or 0) > 0, t)
        check("测试命中 mock 的鉴权头",
              STATE["last_auth"] == "Bearer " + MOCK_KEY, STATE["last_auth"])

        st, r = call("POST", "/insight/llm/test",
                     {"baseUrl": "http://127.0.0.1:%d" % MOCK_PORT, "model": "mock-chat",
                      "apiKey": "wrong-key-000000"}, token)
        bad = r.get("data") or {}
        check("密钥错误时报鉴权失败", bad.get("ok") is False and "鉴权" in (bad.get("message") or ""), bad)

        # ---------- 4. 正常改写 ----------
        print("\n== 4. 启用模型（wording）：回答应变成 hybrid 且带模型署名 ==")
        STATE["mode"] = "good"
        st, r = call("PUT", "/insight/llm/config", {"enabled": True, "scope": "wording"}, token)
        check("已启用", (r.get("data") or {}).get("enabled") is True, r.get("data"))
        st, r = call("GET", "/insight/llm/status", token=token)
        check("状态接口报 hybrid", (r.get("data") or {}).get("mode") == "hybrid", r.get("data"))

        sid2 = new_session(token, "overview")
        d = ask(token, sid2, "本周风险是升还是降", role="overview")
        msg = d.get("message") or {}
        check("mode=hybrid", msg.get("mode") == "hybrid", msg.get("mode"))
        check("回答里出现模型改写标记", "本段由模型改写" in (msg.get("answer") or ""))
        check("回答带模型署名", msg.get("llmModel") == "mock-chat", msg.get("llmModel"))
        check("无降级说明", not msg.get("llmFallback"), msg.get("llmFallback"))
        steps = msg.get("steps") or []
        check("执行过程多一步模型调用",
              any("模型措辞" in (s.get("label") or "") and s.get("status") == "ok" for s in steps),
              [s.get("label") for s in steps])
        check("结论未被模型改写", (msg.get("content") or "") == (msg.get("content") or "").strip())
        check("结论与规则模式完全一致（同一问题同一角色）",
              (msg.get("content") or "") == rule_conclusion,
              "rule=%s | hybrid=%s" % (rule_conclusion[:40], (msg.get("content") or "")[:40]))

        # ---------- 5. 只追加研判 ----------
        print("\n== 5. 切「只追加研判」：正文保留，多出一节「模型研判」 ==")
        st, r = call("PUT", "/insight/llm/config", {"scope": "analysis"}, token)
        check("作用范围已保存", (r.get("data") or {}).get("scope") == "analysis", r.get("data"))
        sid3 = new_session(token, "threat")
        d = ask(token, sid3, "这台机器有没有可疑外联")
        msg = d.get("message") or {}
        ans = msg.get("answer") or ""
        check("研判模式下仍是 hybrid", msg.get("mode") == "hybrid", msg.get("mode"))
        check("正文含「模型研判」小节", "模型研判" in ans)
        check("规则原文仍在（含「判断」小节）", "**判断**" in ans or "判断" in ans)
        before = ans.split("**模型研判**")[0]
        check("研判前的正文仍是完整原文（>300 字）", len(before.strip()) > 300, len(before))

        # ---------- 6. 数字守卫 ----------
        print("\n== 6. 模型编造数字：必须被守卫拦下并回退规则原文 ==")
        STATE["mode"] = "bad_number"
        st, r = call("PUT", "/insight/llm/config", {"scope": "wording"}, token)
        sid4 = new_session(token, "overview")
        d = ask(token, sid4, "本周风险是升还是降", role="overview")
        msg = d.get("message") or {}
        check("被拦下后 mode=rule", msg.get("mode") == "rule", msg.get("mode"))
        check("回答中没有 9999", "9999" not in (msg.get("answer") or ""))
        check("给出降级原因", "数字" in (msg.get("llmFallback") or ""), msg.get("llmFallback"))
        steps = msg.get("steps") or []
        check("执行过程有失败步骤",
              any(s.get("status") == "failed" for s in steps), [s.get("status") for s in steps])

        # ---------- 7. 超时回退 ----------
        print("\n== 7. 模型超时：3s 超时 + 6s 慢响应，必须回退 ==")
        STATE["mode"] = "slow"
        st, r = call("PUT", "/insight/llm/config", {"timeoutMs": 3000}, token)
        check("超时参数已保存", (r.get("data") or {}).get("timeoutMs") == 3000, r.get("data"))
        sid5 = new_session(token, "overview")
        t0 = time.time()
        d = ask(token, sid5, "本周风险是升还是降", role="overview")
        cost = int((time.time() - t0) * 1000)
        msg = d.get("message") or {}
        check("超时后 mode=rule", msg.get("mode") == "rule", msg.get("mode"))
        check("降级原因写明超时", "超时" in (msg.get("llmFallback") or ""), msg.get("llmFallback"))
        check("没有把请求拖到 6s 以上", cost < 6000, "%dms" % cost)

        # ---------- 8. 关闭模型 ----------
        print("\n== 8. 关闭模型：立刻回到纯规则，不再调用模型 ==")
        STATE["mode"] = "good"
        st, r = call("PUT", "/insight/llm/config", {"enabled": False, "timeoutMs": 15000}, token)
        check("已关闭", (r.get("data") or {}).get("enabled") is False, r.get("data"))
        before = STATE["hits"]
        sid6 = new_session(token, "overview")
        d = ask(token, sid6, "本周风险是升还是降", role="overview")
        msg = d.get("message") or {}
        check("关闭后 mode=rule", msg.get("mode") == "rule", msg.get("mode"))
        check("关闭后不再调用模型", STATE["hits"] == before, "%d -> %d" % (before, STATE["hits"]))
        st, r = call("GET", "/insight/llm/status", token=token)
        check("状态接口回到 rule", (r.get("data") or {}).get("mode") == "rule", r.get("data"))

        # ---------- 9. 回归：原有问答不受影响 ----------
        print("\n== 9. 回归：关闭模型后规则回答与接入前一致 ==")
        sid7 = new_session(token, "overview")
        d = ask(token, sid7, "本周风险是升还是降", role="overview")
        msg = d.get("message") or {}
        check("规则回答仍有 4 段以上结构", (msg.get("answer") or "").count("**") >= 6, len(msg.get("answer") or ""))
        check("依据仍齐全", len(msg.get("evidence") or []) >= 2, len(msg.get("evidence") or []))
        check("追问建议仍齐全", len(msg.get("followUps") or []) >= 1, msg.get("followUps"))

        print("\n== 清理测试会话 ==")
        for sid in SESSIONS:
            call("DELETE", "/insight/chat/sessions/%s" % sid, token=token)
        print("  已删除 %d 个测试会话" % len(SESSIONS))
    finally:
        srv.shutdown()

    print("\n结果：%d 通过 / %d 失败" % (passed, failed))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
