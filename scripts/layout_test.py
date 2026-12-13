"""主框架布局自测：菜单独立滚动、菜单不推动右侧、菜单折叠。

依赖：本机 Chrome 带 --remote-debugging-port=9555，5273 已服务构建产物。
用法：python scripts/layout_test.py
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5274")
PORT_KEY = BASE.rsplit(":", 1)[-1].strip("/")
SHOT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".tmp_shots")

VW, VH = 1280, 800

passed = failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [ok] %s" % name)
    else:
        failed += 1
        print("  [FAIL] %s%s" % (name, (" -> %s" % (detail,))[:400] if detail else ""))


def box(c, sel):
    return c.ev(
        "(() => { const e = document.querySelector(%s); if (!e) return null;"
        " const r = e.getBoundingClientRect();"
        " return {w: Math.round(r.width), h: Math.round(r.height),"
        " x: Math.round(r.x), y: Math.round(r.y),"
        " sh: e.scrollHeight, ch: e.clientHeight, st: e.scrollTop}; })()" % repr(sel)
    )


def main():
    c = CDP(port=9555, url_contains=PORT_KEY)
    c.send("Network.enable")
    # 静态服务没发缓存头，重构建后 index.html 会被 Chrome 复用旧副本 → 引用已删除的 chunk，
    # 表现就是整页白屏。测试期间一律禁用缓存。
    c.send("Network.setCacheDisabled", cacheDisabled=True)
    c.send("Emulation.setDeviceMetricsOverride", width=VW, height=VH,
           deviceScaleFactor=1, mobile=False)

    c.navigate(BASE + "/login?_=" + str(int(time.time())), 1.5)
    c.ev(
        "localStorage.setItem('accessToken', 'layout-probe');"
        "localStorage.setItem('username', 'admin');"
        "localStorage.setItem('role', 'ADMIN');"
        "localStorage.removeItem('xdr.sidebar.collapsed');"
        "localStorage.setItem('xdr.sidebar.collapsed', '0'); 'ok'"
    )
    c.navigate(BASE + "/board/ops?_=" + str(int(time.time())), 2.5)
    c.ev("(async () => { const e = document.querySelector('.menu-scroll');"
         " if (e) e.scrollTop = 0; window.scrollTo(0, 0); return 1; })()")
    time.sleep(0.4)

    # ---- 1. 文档层不滚动（整页滚动的根因）
    doc = c.ev(
        "(() => ({ de: document.documentElement.scrollHeight,"
        " dc: document.documentElement.clientHeight,"
        " be: document.body.scrollHeight,"
        " bc: document.body.clientHeight,"
        " iw: window.innerWidth, ow: document.documentElement.clientWidth }))()"
    )
    check("文档根不产生纵向滚动（侧栏溢出不再推整页）",
          doc["de"] - doc["dc"] <= 1, doc)
    check("无横向溢出", doc["de"] is not None and doc["ow"] == doc["iw"], doc)

    # ---- 2. 侧边栏锁在视口内
    side = box(c, ".sidebar-container")
    check("侧边栏高度 == 视口高度", side and side["h"] == VH, side)
    check("侧边栏自身不滚动（由内部菜单容器承担）", side and side["sh"] - side["ch"] <= 1, side)

    # ---- 3. 菜单容器独立滚动
    menu = box(c, ".menu-scroll")
    check("菜单容器高度被限制在侧栏内", menu and menu["h"] < VH, menu)
    check("菜单内容超出时走自身滚动", menu and menu["sh"] > menu["ch"],
          {"scrollHeight": menu and menu["sh"], "clientHeight": menu and menu["ch"]})

    # ---- 4. 菜单滚动不影响右侧内容
    content_before = box(c, ".content-viewport")
    scroll = c.ev(
        "(() => { const m = document.querySelector('.menu-scroll');"
        " if (!m) return null; m.scrollTop = 9999;"
        " return m.scrollTop; })()"
    )
    time.sleep(0.3)
    content_after = box(c, ".content-viewport")
    doc_scroll = c.ev("(() => [window.scrollY, document.documentElement.scrollTop])()")
    check("菜单滚到底（scrollTop 生效）", scroll and scroll > 0, scroll)
    check("菜单滚动时右侧内容区位置不变",
          content_before and content_after
          and content_before["y"] == content_after["y"]
          and content_before["h"] == content_after["h"],
          {"before": content_before, "after": content_after})
    check("菜单滚动时文档未跟滚", doc_scroll == [0, 0], doc_scroll)

    # 菜单最后一项必须可见（能滚到），说明底部没有被裁
    last = c.ev(
        "(() => { const items = [...document.querySelectorAll('.custom-menu .el-menu-item')];"
        " const el = items[items.length - 1]; if (!el) return null;"
        " const r = el.getBoundingClientRect();"
        " return {label: el.innerText.trim(), bottom: Math.round(r.bottom),"
        " vh: window.innerHeight}; })()"
    )
    check("滚到底后最后一项在视口内可见",
          last and last["bottom"] <= last["vh"] + 1 and last["bottom"] > 0, last)

    # 截图前回到菜单顶部，便于人工看第一屏
    c.ev("(() => { const m = document.querySelector('.menu-scroll'); m.scrollTop = 0; return 1; })()")
    time.sleep(0.3)
    c.shot(os.path.join(SHOT_DIR, "layout_expanded.png"))

    # ---- 5. 折叠 / 展开
    c.click(".collapse-btn")
    time.sleep(0.5)
    side_c = box(c, ".sidebar-container")
    content_c = box(c, ".content-viewport")
    check("折叠后侧栏收窄到 64px", side_c and side_c["w"] == 64, side_c)
    check("折叠后右侧内容区变宽", content_c and content_before
          and content_c["w"] > content_before["w"],
          {"before": content_before and content_before["w"], "after": content_c and content_c["w"]})
    check("折叠后菜单项仍全部保留",
          c.ev("(() => document.querySelectorAll('.custom-menu .el-menu-item').length)()") == 13)
    check("折叠后文档仍不滚动",
          c.ev("(() => document.documentElement.scrollHeight"
               " - document.documentElement.clientHeight)()") <= 1)
    c.shot(os.path.join(SHOT_DIR, "layout_collapsed.png"))

    # ---- 6. 折叠状态持久化
    c.send("Page.reload", ignoreCache=True)
    time.sleep(2.5)
    side_r = box(c, ".sidebar-container")
    check("刷新后保持折叠状态", side_r and side_r["w"] == 64, side_r)

    # 复原
    c.click(".collapse-btn")
    time.sleep(0.4)
    side_back = box(c, ".sidebar-container")
    check("可再次展开回 200px", side_back and side_back["w"] == 200, side_back)

    # ---- 7. 全路由巡检：每个页面的框架都不该被侧栏拖走
    routes = ["/dashboard", "/assets", "/alerts", "/baselines", "/policy", "/compliance",
              "/upgrade", "/download", "/board/manage", "/board/ops", "/insight",
              "/settings/llm", "/users"]
    bad = []
    for r in routes:
        c.navigate(BASE + r + "?_=" + str(int(time.time())), 1.6)
        st = c.ev(
            "(() => { const cv = document.querySelector('.content-viewport');"
            " const m = document.querySelector('.menu-scroll');"
            " if (!cv || !m) return {missing: true};"
            " return {docOver: document.documentElement.scrollHeight - document.documentElement.clientHeight,"
            "  cvH: Math.round(cv.getBoundingClientRect().height),"
            "  menuH: Math.round(m.getBoundingClientRect().height),"
            "  vh: window.innerHeight,"
            "  sideW: Math.round((document.querySelector('.sidebar-container')||{getBoundingClientRect:()=>({width:0})}).getBoundingClientRect().width)};"
            "})()"
        )
        ok = (not st.get("missing")) and st["docOver"] <= 1 and st["vh"] - st["cvH"] == 65 \
            and st["menuH"] < st["vh"] and st["sideW"] == 200
        if not ok:
            bad.append((r, st))
    check("13 个路由框架均正常（文档不滚 / 内容区高度 = 视口-65 / 菜单在侧栏内）",
          not bad, bad[:3])

    print("\n%d passed, %d failed" % (passed, failed))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
