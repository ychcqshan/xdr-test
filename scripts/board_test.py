"""运营分析看板（管理视图 / 运营视图）页面自测。

依赖：本机 Chrome 带 --remote-debugging-port=9555，且 5274 已服务构建产物。
用法：
    python scripts/board_test.py
    UI_BASE=http://127.0.0.1:5273 CDP_MATCH=5273 python scripts/board_test.py
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5274")
SHOT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".tmp_shots")

passed = failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [ok] %s" % name)
    else:
        failed += 1
        print("  [FAIL] %s%s" % (name, (" -> %s" % (detail,))[:400] if detail else ""))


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


def texts(c, sel):
    return c.js("return [...document.querySelectorAll(%s)].map(e => e.innerText.trim());" % _q(sel)) or []


def _q(s):
    import json
    return json.dumps(s)


def open_page(c, path, ready_sel, timeout=30):
    c.navigate(BASE + path, 2.0)
    if "/login" in (c.ev("location.href") or ""):
        c.type_into("input[placeholder*='用户']", "admin")
        c.type_into("input[type='password']", "admin123")
        c.click("button.el-button--primary")
        time.sleep(2.5)
        c.navigate(BASE + path, 2.0)
    return poll(c, "!!document.querySelector(%s)" % _q(ready_sel), timeout)


def no_overflow(c):
    return c.js("return document.documentElement.scrollWidth <= window.innerWidth + 1;")


def main():
    c = CDP(int(os.environ.get("CDP_PORT", "9555")), os.environ.get("CDP_MATCH", "5274"))
    c.install_error_hook()
    c.send("Emulation.setDeviceMetricsOverride", width=1600, height=1000, deviceScaleFactor=1, mobile=False)

    # ================= 管理视图 =================
    print("== 1. 管理视图加载 ==")
    check("页面已打开", bool(open_page(c, "/board/manage", ".verdict")), c.ev("location.href"))
    check("五个 KPI", len(texts(c, ".kpi")) == 5, len(texts(c, ".kpi")))
    check("最高优先级用例：无 JS 报错", not c.console_errors(), c.console_errors())

    print("== 2. 态势结论 ==")
    vtitle = c.text(".v-title") or ""
    vtext = c.text(".v-text") or ""
    check("结论标题非空", len(vtitle) > 4, vtitle)
    check("结论正文含终端数", "在管终端" in vtext, vtext[:60])
    check("结论右侧有 4 项摘要", len(texts(c, ".vs")) == 4, len(texts(c, ".vs")))

    print("== 3. KPI 与缺口标注 ==")
    kpi_labels = texts(c, ".k-label")
    check("KPI 标签齐全", all(x in "".join(kpi_labels) for x in ["失陷风险", "探针覆盖", "版本风险", "处置积压"]), kpi_labels)
    check("暴露面标注数据缺口", bool(c.js(
        "return [...document.querySelectorAll('.kpi')].some(k => k.innerText.includes('暴露面') && k.classList.contains('is-gap'));")))
    check("探针覆盖给出在线/总数", "/" in "".join(texts(c, ".kpi .k-val")))

    print("== 4. 部门风险排名 ==")
    heads = texts(c, ".board-card .board-tbl th") or texts(c, ".board-tbl th")
    check("列头写明高危告警与离线终端", ("高危告警" in "".join(heads)) and ("离线终端" in "".join(heads)), heads)
    # 部门是否登记随数据变化：有未登记的就应成组并给补录引导，全都登记了就不该再出现这两样
    dept_names = c.js(
        "return [...document.querySelectorAll('.board-tbl tbody tr')]"
        ".map(tr => (tr.children[0] ? tr.children[0].innerText.trim() : '')).filter(Boolean)") or []
    gap_text = c.text(".board-gap") or ""
    has_undept = any("未登记部门" in d for d in dept_names)
    check("部门排名按部门分组", len(dept_names) > 0 and all(dept_names), dept_names)
    check("未登记部门成组与补录引导一致", has_undept == ("补录" in gap_text),
          f"depts={dept_names} gap={gap_text[:40]}")

    print("== 5. 合规达标 ==")
    rate = c.text(".ring-num") or ""
    note = c.text(".comp-note") or ""
    check("全为警告时不直接给达标率", rate.strip() in ("—", "-"), rate)
    check("说明为什么不给达标率", "不计算达标率" in note or "警告" in note, note[:60])
    gaps = texts(c, ".gap-item .txt")
    check("不达标/警告条目已去重", len(gaps) == len(set(gaps)), gaps)
    check("条目带责任部门", all("责任部门" in g for g in gaps) if gaps else True, gaps[:2])

    print("== 6. 运营效能与事件 ==")
    eff = texts(c, ".eff-i .k")
    check("效能 4 项", len(eff) == 4, eff)
    check("MTTR 无数据时显示破折号", bool(c.js(
        "return [...document.querySelectorAll('.eff-i')].some(e => e.innerText.includes('MTTR')"
        " && e.querySelector('.v').innerText.trim() === '—');")))
    check("MTTR 说明原因", "无法计算" in (c.js(
        "return [...document.querySelectorAll('.eff-i')].filter(e => e.innerText.includes('MTTR'))[0].innerText") or ""))
    check("重点事件有明细", len(texts(c, ".tl-i")) >= 1, len(texts(c, ".tl-i")))

    print("== 7. 待决策事项 ==")
    dc = texts(c, ".dc .hd b")
    check("有待决策条目", len(dc) >= 1, dc)
    check("决策项带跳转动作", len(texts(c, ".act-link")) >= 1, len(texts(c, ".act-link")))

    print("== 8. 管理视图布局 ==")
    check("无横向溢出", bool(no_overflow(c)))
    check("内容区可滚动到下方区块", bool(c.js(
        "const el = document.querySelector('.content-viewport');"
        " return el ? el.scrollHeight > el.clientHeight + 1 : false;")))
    c.shot(os.path.join(SHOT_DIR, "bt_manage.png"))

    # ================= 运营视图 =================
    print("== 9. 运营视图加载 ==")
    c.js("const b=[...document.querySelectorAll('.bs-btn')].find(x=>x.innerText.includes('运营视图')); if(b) b.click(); return 'ok';")
    ok = poll(c, "!!document.querySelector('.shift')", 20)
    check("从管理视图切到运营视图", ok, c.ev("location.href"))
    check("路由已切换", "/board/ops" in (c.ev("location.href") or ""), c.ev("location.href"))

    print("== 10. 班次与统计 ==")
    check("班次名称非空", len(c.text(".sh-name") or "") > 4, c.text(".sh-name"))
    bar = c.js("const i=document.querySelector('.sh-bar i'); return i ? i.style.width : null;")
    check("班次进度条有宽度", bool(bar) and bar != "0%", bar)
    check("班次统计 4 项", len(texts(c, ".sh-stat")) == 4, len(texts(c, ".sh-stat")))

    print("== 11. 待办队列 ==")
    rows = c.js("return document.querySelectorAll('.board-tbl tbody tr').length;")
    check("队列有数据", bool(rows) and rows > 0, rows)
    pri = texts(c, ".pri")
    check("优先级标签存在", len(pri) > 0, pri[:5])
    order = c.js("return [...document.querySelectorAll('.pri')].map(e => e.innerText.trim());")
    weight = {"P0": 0, "P1": 1, "P2": 2, "P3": 3}
    seq = [weight.get(x, 9) for x in (order or [])]
    check("按优先级升序排列", seq == sorted(seq), order[:8])

    print("== 12. 处置工作台 ==")
    wb_name = c.text(".wb-name") or ""
    check("工作台聚焦终端", len(wb_name) > 0, wb_name)
    counts = texts(c, ".wc span")
    check("只展示关键资产面", "流量" not in "".join(counts) and "DNS" not in "".join(counts), counts)
    check("资产面 ≤6 项", len(counts) <= 6, len(counts))
    wb_meta = c.text(".wb-meta") or ""
    check("部门为空时显示未登记部门", "未登记部门" in wb_meta or "-" not in wb_meta, wb_meta)
    check("近期告警列出", len(texts(c, ".wba")) >= 1, len(texts(c, ".wba")))

    print("== 13. 误报治理与交接 ==")
    fps = texts(c, ".board-card .board-gap") or texts(c, ".board-gap")
    check("误报给出统计口径说明", any("误报" in x or "忽略" in x for x in fps), fps[:1])
    ho = texts(c, ".ho-k")
    check("交接 4 项", len(ho) == 4, ho)

    print("== 14. 运营视图布局 ==")
    check("无横向溢出", bool(no_overflow(c)))
    check("无 JS 报错", not c.console_errors(), c.console_errors())
    c.shot(os.path.join(SHOT_DIR, "bt_ops.png"))

    # ================= 三视图切换 =================
    print("== 15. 三视图切换 ==")
    c.js("const b=[...document.querySelectorAll('.bs-btn')].find(x=>x.innerText.includes('智能问答')); if(b) b.click(); return 'ok';")
    ok = poll(c, "!!document.querySelector('.insight-page')", 20)
    check("切到智能问答", ok, c.ev("location.href"))
    c.navigate(BASE + "/board/manage", 2.0)
    check("可直接访问管理视图", bool(poll(c, "!!document.querySelector('.verdict')", 15)))

    print()
    print("===== 看板结果：%d 通过 / %d 失败 =====" % (passed, failed))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
