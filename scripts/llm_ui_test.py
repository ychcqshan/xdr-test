"""大模型配置页（/settings/llm）浏览器端到端自测。

依赖：本机 Chrome 带 --remote-debugging-port=9555；前端已在 UI_BASE 上运行。
默认跑开发服务器 5273；用 UI_BASE=http://127.0.0.1:5274 CDP_MATCH=5274 可验收构建产物。

自带的 mock 模型服务与 llm_smoke.py 共用，所以测试不需要任何真实 API Key。
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402
from llm_smoke import MOCK_KEY, MOCK_PORT, STATE, start_mock  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
CDP_MATCH = os.environ.get("CDP_MATCH", "5273")
CDP_PORT = int(os.environ.get("CDP_PORT", "9555"))
SHOT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".tmp_shots")

passed = failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [ok] %s" % name)
    else:
        failed += 1
        print("  [FAIL] %s%s" % (name, (" -> %s" % (detail,))[:500] if detail else ""))


def js_click_text(c, text):
    return c.js(
        "const b=[...document.querySelectorAll('button')].find(x=>x.innerText.replace(/\\s+/g,'').includes(%s));"
        "if(!b) return 'no-btn'; b.click(); return 'ok';" % _q(text)
    )


def _q(s):
    import json
    return json.dumps(s, ensure_ascii=False)


def poll(c, expr, timeout=30, interval=0.35):
    end = time.time() + timeout
    while time.time() < end:
        try:
            v = c.js("return (%s);" % expr)
            if v:
                return v
        except Exception:
            pass
        time.sleep(interval)
    return None


def login(c):
    c.navigate(BASE + "/settings/llm", 2.5)
    if "/login" in (c.ev("location.href") or ""):
        c.type_into("input[placeholder*='用户']", "admin")
        c.type_into("input[type='password']", "admin123")
        c.click("button.el-button--primary")
        time.sleep(2.5)
        c.navigate(BASE + "/settings/llm", 2.5)


def main():
    srv = start_mock()
    STATE["mode"] = "good"
    c = CDP(CDP_PORT, CDP_MATCH)
    c.install_error_hook()
    try:
        c.send("Emulation.setDeviceMetricsOverride", width=1600, height=1000,
               deviceScaleFactor=1, mobile=False)
        login(c)

        print("== 1. 页面骨架 ==")
        check("进入大模型配置页", bool(poll(c, "!!document.querySelector('.llm-page')", 20)),
              c.ev("location.href"))
        check("标题正确", "大模型配置" in (c.text(".elite-title") or ""), c.text(".elite-title"))
        presets = c.js("return [...document.querySelectorAll('.preset')].map(e=>e.innerText)")
        check("预设服务商可一键快填", presets and len(presets) >= 5, presets)
        scopes = c.js("return [...document.querySelectorAll('.scope-group .el-radio-button')].map(e=>e.innerText)")
        check("三种模型参与方式", scopes and len(scopes) == 3, scopes)
        check("右侧三张说明卡", c.js("return document.querySelectorAll('.side-card').length") == 3)
        c.shot(os.path.join(SHOT_DIR, "llm_01_page.png"))

        print("== 2. 快填 + 测试连接 ==")
        check("点击预设填入地址", js_click_text(c, "DeepSeek") == "ok")
        time.sleep(0.6)
        addr = c.js("return (document.querySelector(\"input[placeholder*='https']\")||{}).value")
        check("地址被预设填充", bool(addr and "deepseek" in addr), addr)

        c.type_into("input[placeholder*='https']", "http://127.0.0.1:%d" % MOCK_PORT)
        c.type_into("input[placeholder='deepseek-chat']", "mock-chat")
        time.sleep(0.3)
        ep = c.text(".hint code")
        check("地址拼接预览正确", bool(ep and ep.endswith("/v1/chat/completions")), ep)
        c.type_into("input[type='password']", MOCK_KEY)
        time.sleep(0.3)

        js_click_text(c, "测试连接")
        ok = poll(c, "!!document.querySelector('.test-result.ok')", 25)
        check("连通测试成功", bool(ok), c.text(".test-result"))
        check("显示模型回复", "正常" in (c.text(".test-result") or ""), c.text(".test-result"))
        c.shot(os.path.join(SHOT_DIR, "llm_02_test.png"))

        print("== 3. 启用并保存 ==")
        c.js("const s=document.querySelector('.el-switch'); if(s) s.click(); return 'ok';")
        time.sleep(0.4)
        js_click_text(c, "保存配置")
        time.sleep(2)
        chip = c.text(".state-chip") or ""
        check("状态变为已启用", "已启用" in chip, chip)
        check("保存后密钥输入被清空（不留在页面上）",
              c.js("return (document.querySelector(\"input[type='password']\")||{}).value") == "")

        print("== 4. 问答页徽标与署名 ==")
        c.navigate(BASE + "/insight", 3)
        badge = poll(c, "(document.querySelector('.mode-badge')||{}).innerText", 20)
        check("徽标显示「规则 + 模型」", "模型" in (badge or ""), badge)

        # 新建会话：历史会话里的回答是接入模型之前生成的，不能拿它验证署名
        c.js("const b=document.querySelector('.new-btn'); if(b) b.click(); return 'ok';")
        time.sleep(1.5)
        c.js("const s=document.querySelector('.sug'); if(s) s.click(); return 'ok';")
        got = poll(c, "!!document.querySelector('.ans-llm')", 45)
        check("回答卡片出现模型署名", bool(got), c.text(".ans-llm"))
        check("署名是当前模型", "mock-chat" in (c.text(".ans-llm") or ""), c.text(".ans-llm"))
        body = c.js(
            "const a=[...document.querySelectorAll('.ans-body')].pop(); return a? a.innerText.slice(0,200): ''")
        check("正文由模型改写（带标记）", "本段由模型改写" in (body or ""), body)
        check("没有降级提示条", not c.js("return !!document.querySelector('.llm-fallback')"))
        c.shot(os.path.join(SHOT_DIR, "llm_03_hybrid_answer.png"))

        print("== 5. 编造数字时回退（守卫可见） ==")
        STATE["mode"] = "bad_number"
        before = c.js("return document.querySelectorAll('.msg.assistant .answer').length") or 0
        c.type_into(".input-box textarea", "那这台机器呢")
        time.sleep(0.4)
        c.click(".send-btn")
        poll(c, "document.querySelectorAll('.msg.assistant .answer').length > %d" % before, 45)
        time.sleep(1)
        fb = c.text(".llm-fallback")
        check("回答卡出现降级说明", bool(fb), fb)
        check("降级说明点名数字守卫", "数字" in (fb or ""), fb)
        check("正文回退为规则原文", "本段由模型改写" not in (c.js(
            "const a=[...document.querySelectorAll('.ans-body')].pop(); return a? a.innerText: ''") or ""))
        c.shot(os.path.join(SHOT_DIR, "llm_04_fallback.png"))

        print("== 6. 关闭模型 ==")
        STATE["mode"] = "good"
        c.navigate(BASE + "/settings/llm", 2.5)
        js_click_text(c, "临时关闭模型")
        time.sleep(2)
        chip = c.text(".state-chip") or ""
        check("状态变为已关闭", "已关闭" in chip, chip)
        c.navigate(BASE + "/insight", 3)
        badge = poll(c, "(document.querySelector('.mode-badge')||{}).innerText", 15)
        check("徽标回到「规则模式」", (badge or "").strip() == "规则模式", badge)

        print("== 7. 控制台无报错 ==")
        errs = c.console_errors() or []
        check("无 JS 报错", len(errs) == 0, errs)
        check("无横向溢出", c.js(
            "return document.documentElement.scrollWidth <= window.innerWidth + 1"), c.js(
            "return [document.documentElement.scrollWidth, window.innerWidth]"))
    finally:
        try:
            c.close()
        except Exception:
            pass
        srv.shutdown()

    print("\n结果：%d 通过 / %d 失败" % (passed, failed))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
