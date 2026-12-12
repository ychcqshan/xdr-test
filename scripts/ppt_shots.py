"""为投资人汇报 PPT 抓取真实系统页面截图。

依赖：
- 后端 8000 已就绪
- 静态验收服务（serve_dist.py）在 UI_BASE 上服务构建产物
- 本机 Chrome 带 --remote-debugging-port=9555

用法：
    UI_BASE=http://127.0.0.1:5273 CDP_MATCH=5273 CDP_PORT=9555 \
        python scripts/ppt_shots.py

产物：docs/ppt/xdr-platform-report/assets/*.png
同时打印各页关键文案，供写图注时对齐真实数据（图注不得编数字）。
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402
from board_test import open_page  # noqa: E402  复用登录流程，避免凭据在本脚本里再写一遍

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
CDP_PORT = int(os.environ.get("CDP_PORT", "9555"))
CDP_MATCH = os.environ.get("CDP_MATCH", "5273")
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(ROOT, "docs", "ppt", "xdr-platform-report", "assets")

VIEW_W, VIEW_H = 1600, 1000


def poll(c, expr, timeout=25, interval=0.3):
    end = time.time() + timeout
    while time.time() < end:
        try:
            if c.js("return (%s);" % expr):
                return True
        except Exception:
            pass
        time.sleep(interval)
    return False


def digest(c, n=14):
    """取页面可见文案，供图注对齐真实数据"""
    txt = c.js(
        "const t = document.body.innerText.replace(/\\n{2,}/g, '\\n').trim();"
        "return t.split('\\n').map(s => s.trim()).filter(Boolean).slice(0, 120);"
    ) or []
    print("  --- 可见文案（前 %d 行）---" % n)
    for line in txt[12:12 + n]:
        print("    %s" % line[:90])
    return txt


def main():
    os.makedirs(OUT, exist_ok=True)
    c = CDP(port=CDP_PORT, url_contains=CDP_MATCH)
    c.send("Emulation.setDeviceMetricsOverride", width=VIEW_W, height=VIEW_H,
           deviceScaleFactor=2, mobile=False)

    if not open_page(c, "/dashboard", ".content-viewport"):
        print("登录失败，无法截图")
        return 1

    shots = [
        ("/dashboard", "01-dashboard.png", "总览", None),
        ("/board/manage", "02-board-manage.png", "管理视图", ".verdict"),
        ("/board/ops", "03-board-ops.png", "运营视图", ".queue, .ops-page, .content-viewport"),
    ]

    for path, fname, label, ready in shots:
        c.navigate(BASE + path, 2.5)
        if ready:
            for sel in ready.split(","):
                if poll(c, "!!document.querySelector('%s')" % sel.strip(), 15):
                    break
        time.sleep(2.5)  # 等图表动画落定
        c.shot(os.path.join(OUT, fname))
        print("[shot] %s %s" % (label, fname))
        digest(c)

    # 智能问答：先截首屏（用什么问、有什么角色），再点第一个建议问题截回答
    c.navigate(BASE + "/insight", 2.5)
    poll(c, "!!document.querySelector('.sug')", 20)
    time.sleep(1.0)
    c.shot(os.path.join(OUT, "04-insight-home.png"))
    print("[shot] 智能问答首屏 04-insight-home.png")
    digest(c)
    q = c.js(
        "const b = document.querySelector('.sug'); if (!b) return 'no-sug';"
        "const t = b.innerText; b.click(); return t;"
    )
    print("[ask] %s" % q)
    poll(c, "document.querySelectorAll('.msg.assistant').length > 0", 40)
    # 等正文稳定（流式或分段渲染时不抖）
    last = ""
    for _ in range(40):
        cur = c.js("const e = document.querySelector('.msg.assistant'); return e ? e.innerText.trim() : '';") or ""
        if cur and cur == last and len(cur) > 80:
            break
        last = cur
        time.sleep(0.5)
    time.sleep(1.2)
    c.shot(os.path.join(OUT, "04-insight-answer.png"))
    print("[shot] 智能问答 04-insight-answer.png")
    print("  --- 回答正文 ---")
    print(last[:1200])

    c.close()
    print("\n产物目录：%s" % OUT)
    for f in sorted(os.listdir(OUT)):
        if f.endswith(".png"):
            print("  %s  %.1f KB" % (f, os.path.getsize(os.path.join(OUT, f)) / 1024.0))
    return 0


if __name__ == "__main__":
    sys.exit(main())
