"""为「四大部分」产品汇报 PPT 抓取 v2.13.0 真实页面截图（6 个核心功能一页一张）。

依赖：
- 后端 8000 就绪，本地库有数据
- serve_dist.py 在 5273 服务 xdr-release-v2.13.0/frontend
- 本机 Chrome --remote-debugging-port=9555

用法：
    UI_BASE=http://127.0.0.1:5273 CDP_MATCH=5273 CDP_PORT=9555 \
        D:/programs/anaconda3/python.exe scripts/ppt_shots_v2.py
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402
from board_test import open_page  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
CDP_PORT = int(os.environ.get("CDP_PORT", "9555"))
CDP_MATCH = os.environ.get("CDP_MATCH", "5273")
AGENT = os.environ.get("ASSET_ID", "2ed482341889fe5b15b3a9f7adb5b97d")
AGENT_NO = os.environ.get("AGENT_NO", "AGENT-C5A18802691D425F")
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


def click_tab(c, label):
    """点 Element Plus 标签页（按可见文字匹配）"""
    ok = c.js(
        "const items = [...document.querySelectorAll('.el-tabs__item')];"
        "const t = items.find(e => e.innerText.trim() === %r);"
        "if (!t) return false; t.click(); return true;" % label
    )
    time.sleep(1.2)
    return bool(ok)


def digest(c, n=10):
    txt = c.js(
        "const t = document.body.innerText.replace(/\\n{2,}/g, '\\n').trim();"
        "return t.split('\\n').map(s => s.trim()).filter(Boolean).slice(0, 140);"
    ) or []
    for line in txt[0:n]:
        print("    %s" % line[:90])


SHOTS = [
    # (路径, 文件名, 标签, 就绪选择器, 需要点的标签页)
    # 资产详情页的 :id 是资产主键，agentId 走 query（页面里 route.query.agentId）
    ("/assets/" + AGENT + "?agentId=" + AGENT_NO, "10-asset-traffic.png", "资产测绘·网络流量", ".activity-detail, .content-viewport", "网络流量"),
    ("/baselines", "11-baseline.png", "安全基线核查", ".content-viewport", None),
    ("/alerts", "12-alerts.png", "威胁告警", ".content-viewport", None),
    ("/policy", "13-policy.png", "策略管控", ".content-viewport", None),
    ("/board/manage", "14-board-manage.png", "管理视图", ".verdict", None),
    ("/board/ops", "15-board-ops.png", "运营视图", ".content-viewport", None),
    ("/insight", "16-insight-answer.png", "智能问答", ".sug", None),
]


def main():
    os.makedirs(OUT, exist_ok=True)
    c = CDP(port=CDP_PORT, url_contains=CDP_MATCH)
    c.send("Emulation.setDeviceMetricsOverride", width=VIEW_W, height=VIEW_H,
           deviceScaleFactor=2, mobile=False)

    if not open_page(c, "/dashboard", ".content-viewport"):
        print("登录失败，无法截图")
        return 1

    for path, fname, label, ready, tab in SHOTS:
        c.navigate(BASE + path, 2.6)
        if ready:
            for sel in ready.split(","):
                if poll(c, "!!document.querySelector('%s')" % sel.strip(), 15):
                    break
        if tab:
            print("  [tab] %s -> %s" % (label, tab if click_tab(c, tab) else "未找到"))
        time.sleep(2.6)  # 等图表与轮询落定
        c.shot(os.path.join(OUT, fname))
        print("[shot] %s  %s" % (label, fname))
        digest(c)

    # 智能问答：点第一个建议问题，取真实回答
    c.navigate(BASE + "/insight", 2.5)
    poll(c, "!!document.querySelector('.sug')", 20)
    q = c.js(
        "const b = document.querySelector('.sug'); if (!b) return 'no-sug';"
        "const t = b.innerText; b.click(); return t;"
    )
    print("  [ask] %s" % q)
    poll(c, "document.querySelectorAll('.msg.assistant').length > 0", 40)
    last = ""
    for _ in range(40):
        cur = c.js("const e = document.querySelector('.msg.assistant'); return e ? e.innerText.trim() : '';") or ""
        if cur and cur == last and len(cur) > 80:
            break
        last = cur
        time.sleep(0.5)
    time.sleep(1.2)
    c.shot(os.path.join(OUT, "16-insight-answer.png"))
    print("[shot] 智能问答回答 16-insight-answer.png")
    print("  --- 回答正文 ---")
    print(last[:900])

    c.close()
    print("\n产物目录：%s" % OUT)
    for f in sorted(os.listdir(OUT)):
        if f.endswith(".png"):
            print("  %-26s %.0f KB" % (f, os.path.getsize(os.path.join(OUT, f)) / 1024.0))
    return 0


if __name__ == "__main__":
    sys.exit(main())
