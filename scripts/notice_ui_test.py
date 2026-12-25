#!/usr/bin/env python3
"""通知中心与 toast 的界面级验证（第二轮 #98）。

<h3>为什么这个脚本跑在 dev server（5173）而不是生产产物（5273）</h3>
生产产物里所有模块被打进 hash 包，浏览器侧**拿不到** `notify` / `toasts` 这些导出，
只能靠真实点击去触发——而 toast 的绝大多数调用点在"某个操作失败"的分支里
（导出失败、保存失败、401 过期），靠点击很难稳定复现，更没法验证
「连续 5 条要不要裁到 3 条」「容器没挂载时降级到 ElMessage」这类路径。

dev server 下 `/src/components/feedback/toastStore.ts` 可以直接 `import()`，
拿到的是**同一个模块实例**（Vite 的 module graph 是单例），所以这里注入的
toast 与真实业务代码调用的 toast 完全等价——不是另建一套假实现。

后端接口仍走真实网关（8000），未读数与面板条目都从 `/api/v1/notifications` 校对。

依赖：
  - vite dev 在 5173（cd xdr-frontend && npm run dev）
  - Chrome 带 --remote-debugging-port=9555
  - 后端 8000 在跑，artifacts/dscheck/token.txt 有 ADMIN 令牌
用法：python scripts/notice_ui_test.py
"""
import json
import os
import sys
import time
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://localhost:5173")
API = os.environ.get("API_BASE", "http://127.0.0.1:8000/api/v1")
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOKEN_FILE = os.path.join(ROOT, "artifacts", "dscheck", "token.txt")

passed = 0
failed = []
notes = []


def check(ok, label, detail=""):
    global passed
    if ok:
        passed += 1
        print(f"PASS {label}" + (f"  [{detail}]" if detail else ""))
    else:
        failed.append(label)
        print(f"FAIL {label}" + (f"  [{detail}]" if detail else ""))


def note(label, detail=""):
    """已知缺口/观察项：不计入 PASS，也绝不混进 FAIL 掩盖。

    这一类是「用户要求里有、当前实现还没做」的条目。把它写成 PASS 是自欺，
    写成 FAIL 又会被当成回归噪声，所以单独列出来在末尾汇总。
    """
    notes.append(label)
    print(f"NOTE {label}" + (f"  [{detail}]" if detail else ""))


def api(path):
    """直连网关取一个 JSON。必须清代理：HTTP_PROXY 会让 127.0.0.1 也走代理。"""
    token = open(TOKEN_FILE, encoding="utf-8").read().strip()
    op = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(API + path, headers={"Authorization": "Bearer " + token})
    with op.open(req, timeout=15) as r:
        return json.load(r)


def poll(c, expr, timeout=15, interval=0.25):
    end = time.time() + timeout
    while time.time() < end:
        try:
            v = c.js(f"return ({expr});")
            if v:
                return v
        except Exception:  # noqa: BLE001
            pass
        time.sleep(interval)
    return None


def run():
    if not os.path.exists(TOKEN_FILE):
        print("缺少令牌文件，先跑 scripts/mint_test_token.py")
        return 1
    token = open(TOKEN_FILE, encoding="utf-8").read().strip()

    # ── 接口基准值：界面要与之对齐，不能只和自己的硬编码对齐 ──
    unread_api = api("/notifications/unread").get("data") or {}
    list_api = api("/notifications?limit=20").get("data") or {}
    want_unread = int(unread_api.get("total") or 0)
    want_rows = len(list_api.get("items") or [])
    print(f"接口基准：unread={want_unread}  list={want_rows}  truncated={list_api.get('truncated')}")
    if want_unread == 0:
        print("!! 库里没有待处置事项，本脚本的多数断言将失去意义，先在环境里造几条高危告警")
        return 1

    # 新开标签页：不复用 5273 那个，避免两个构建产物互相干扰
    req = urllib.request.Request("http://127.0.0.1:9555/json/new?url=about:blank", method="PUT")
    with urllib.request.urlopen(req, timeout=10) as r:
        ws = json.load(r)["webSocketDebuggerUrl"]
    c = CDP(ws_url=ws)

    c.navigate(BASE + "/login", wait=3.5)
    c.js(f"localStorage.setItem('accessToken', {json.dumps(token)});"
         f"localStorage.setItem('username', 'admin');"
         f"localStorage.setItem('role', 'ADMIN');")
    c.navigate(BASE + "/alerts", wait=4.5)
    c.install_error_hook()

    # 模块句柄：与业务代码同一实例
    ready = c.js("""
        try { window.__ts = await import('/src/components/feedback/toastStore.ts'); return 'ok'; }
        catch (e) { return 'ERR ' + String(e).slice(0, 160); }
    """)
    check(ready == "ok", "0.1 能在页面里拿到 toastStore 模块（dev 单例，与业务同实例）", str(ready))
    if ready != "ok":
        c.close()
        return 1

    print()
    print("=" * 96)
    print("0. 页面基线")
    print("=" * 96)
    body_ok = c.js("return !!document.querySelector('.page-main, .app-main, main');")
    check(bool(body_ok), "0.2 应用渲染成功（不是白屏）", str(body_ok))
    check(c.js("return window.__ts.mounted.value;") is True, "0.3 toast 容器已挂载（mounted=true）", "")

    print()
    print("=" * 96)
    print("1. 顶栏铃铛：显示真实未读数")
    print("=" * 96)
    bell = c.js("""
        const b = document.querySelector('.notice-bell');
        if (!b) return null;
        const badge = b.querySelector('.bell-badge');
        return {text: badge ? badge.innerText.trim() : null,
                label: b.getAttribute('aria-label'),
                hasUnread: b.classList.contains('has-unread')};
    """)
    check(bell is not None, "1.1 顶栏存在通知铃铛", str(bell))
    got = None
    if bell:
        got = int(bell["text"]) if (bell["text"] or "").isdigit() else bell["text"]
    check(got == min(want_unread, 99) or (want_unread > 99 and got == "99+"),
          "1.2 铃铛数字 == 接口未读数（不是硬编码 5）",
          f"界面={got} 接口={want_unread}")
    check(bool(bell and bell.get("hasUnread")) == (want_unread > 0),
          "1.3 有未读时铃铛标记 has-unread", str(bell and bell.get("hasUnread")))
    check(bool(bell and str(want_unread) in (bell.get("label") or "")),
          "1.4 aria-label 播报真实条数（屏幕阅读器可读）", str(bell and bell.get("label")))

    print()
    print("=" * 96)
    print("2. 通知面板")
    print("=" * 96)
    c.click(".notice-bell")
    opened = poll(c, "!!document.querySelector('.notice-panel')")
    check(bool(opened), "2.1 点击铃铛打开通知面板", "")

    box = c.js("""
        const p = document.querySelector('.notice-panel');
        if (!p) return null;
        const r = p.getBoundingClientRect();
        const cs = getComputedStyle(p);
        return {w: Math.round(r.width), h: Math.round(r.height),
                top: Math.round(r.top), right: Math.round(window.innerWidth - r.right),
                radius: cs.borderTopLeftRadius, pad: cs.paddingTop};
    """)
    check(bool(box), "2.2 面板有实际尺寸", str(box))
    if box:
        check(abs(box["w"] - 344) <= 1, "2.3 面板宽度 344px（按 4B 规格）", f"{box['w']}px")
        check(box["radius"].startswith("24"), "2.4 面板圆角 24px", box["radius"])
        check(box["top"] >= 40 and box["right"] >= 0, "2.5 定位在右上（不溢出视口）",
              f"top={box['top']} right={box['right']}")

    rows = poll(c, f"document.querySelectorAll('.notice-panel .notice-row').length === {want_rows} "
                   f"? document.querySelectorAll('.notice-panel .notice-row').length : 0",
                timeout=10)
    if not rows:
        rows = c.js("return document.querySelectorAll('.notice-panel .notice-row').length;")
    check(rows == want_rows, "2.6 面板条目数 == 接口条数", f"界面={rows} 接口={want_rows}")

    # 归并的关键证据：重复次数要可见，且不等于"一条告警一条"。
    # 这里必须限定 rows>0：面板还在加载时这些断言会拿到空数组，
    # 而 all([]) 恒真、空集合比较也恒真 —— 会变成"一条数据都没有却报通过"。
    repeated = c.js("""
        return [...document.querySelectorAll('.notice-panel .repeat')]
          .map(e => e.innerText.trim());
    """)
    nums = [int("".join(ch for ch in x if ch.isdigit()) or 0) for x in (repeated or [])]
    check(bool(rows) and any(n > 1 for n in nums),
          "2.7 归并后的重复次数 ×N 可见（证明通知是事件而非告警行）",
          f"{repeated}")

    # 归并的另一面：标题不应重复出现（同一事件被拆成多行说明归并键失效）
    titles = c.js("""
        return [...document.querySelectorAll('.notice-panel .notice-row-title')]
          .map(e => e.innerText.trim());
    """)
    check(bool(rows) and len(titles or []) == rows,
          "2.8 每行都有标题", f"{len(titles or [])} / {rows} 行")
    # 归并的正确性判据是「标题+终端」这个组合不重复，而不是标题不重复：
    # 同一个「可疑 PowerShell 脚本块」出现在两台终端上，是两件要分别处置的事，
    # 归并键本身就含 agentId，所以它们本就应该各占一行。
    # 只有「同一终端 + 同一标题」出现两行，才说明归并键失效。
    pairs = c.js("""
        return [...document.querySelectorAll('.notice-panel .notice-row')].map(r => {
          const t = r.querySelector('.notice-row-title');
          const a = r.querySelector('.agent');
          return (t ? t.innerText.trim() : '?') + '||' + (a ? a.innerText.trim() : '?');
        });
    """)
    check(bool(rows) and len(set(pairs or [])) == len(pairs or []),
          "2.8b 「终端+标题」不重复（同终端同类事件已归并成一行）", str(pairs))

    kinds = c.js("""
        return [...document.querySelectorAll('.notice-panel .notice-meta .tag')]
          .map(e => e.innerText.trim());
    """)
    check(bool(rows) and len(kinds or []) == rows and all(k for k in (kinds or [])),
          "2.9 每条都有来源标签（告警/检测）", f"{len(kinds or [])} / {rows}：{set(kinds or [])}")

    # 长文本：摘要必须被裁剪，不能把面板撑开
    layout = c.js("""
        const p = document.querySelector('.notice-panel');
        const overs = [...p.querySelectorAll('.notice-summary')]
          .filter(e => e.scrollWidth > e.clientWidth + 2).length;
        return {panelOverflow: p.scrollWidth > p.clientWidth + 2,
                rows: p.querySelectorAll('.notice-row').length, overs};
    """)
    check(not layout["panelOverflow"], "2.10 长摘要不撑破面板（横向无溢出）", str(layout))

    # Esc 关闭：面板必须自己能获得焦点，否则 @keydown.esc 永远收不到
    focus_ok = c.js("return document.activeElement === document.querySelector('.notice-panel')")
    check(bool(focus_ok), "2.11 面板打开后自动获得焦点（tabindex=-1 + 先聚焦再请求）",
          f"activeElement 命中={focus_ok}")
    esc_works = c.js("""
        const p = document.querySelector('.notice-panel');
        p.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true}));
        await new Promise(r => setTimeout(r, 300));
        return !document.querySelector('.notice-panel');
    """)
    check(bool(esc_works), "2.11b Esc 关闭面板（键盘可关闭）", "")

    # 用遮罩重开，验证点击外部关闭
    c.js("return 'x';")
    c.click(".notice-bell")
    poll(c, "!!document.querySelector('.notice-panel')")
    c.js("""
        const ov = document.querySelector('.notice-overlay');
        if (ov) ov.click();
        await new Promise(r => setTimeout(r, 300));
        return 'ok';
    """)
    gone = c.js("return !document.querySelector('.notice-panel');")
    check(bool(gone), "2.12 点遮罩关闭面板", "")

    lock = c.js("return document.body.style.overflow || '(empty)';")
    check(lock == "(empty)" or lock == "", "2.13 面板关闭后恢复 body 滚动", str(lock))

    print()
    print("=" * 96)
    print("3. Toast 渲染规格")
    print("=" * 96)
    c.js("window.__ts.clearAll(); return 'ok';")
    time.sleep(0.5)

    c.js("window.__ts.notify.success('策略已下发', '共 12 台终端将在下一轮心跳生效'); return 'ok';")
    seen = poll(c, "!!document.querySelector('.toast-card')", timeout=8)
    check(bool(seen), "3.1 notify.success 渲染出 toast 卡片", "")

    # 必须等入场动画（500ms，从 -10px 落下）走完再量位置：
    # 动画中途 top 会读到 3px 这种值，那不是布局错，而是 transform 还没归位。
    # 这类"取样太早"的断言会把正确实现判成缺陷。
    time.sleep(0.75)
    spec = c.js("""
        const el = document.querySelector('.toast-card');
        if (!el) return null;
        const r = el.getBoundingClientRect();
        const cs = getComputedStyle(el);
        const host = document.querySelector('.toast-host');
        return {
          h: Math.round(r.height), w: Math.round(r.width),
          top: Math.round(r.top),
          centerOff: Math.round(Math.abs((r.left + r.width / 2) - window.innerWidth / 2)),
          radius: cs.borderTopLeftRadius,
          bg: cs.backgroundImage.slice(0, 60),
          border: cs.borderTopWidth + ' ' + cs.borderTopColor,
          shadow: cs.boxShadow.split(',').length,
          inTopLayer: !!(host && host.matches && host.matches(':popover-open')),
          msg: el.querySelector('.toast-msg')?.innerText,
          detail: el.querySelector('.toast-detail')?.innerText || null,
        };
    """)
    check(bool(spec), "3.2 读到卡片几何与样式", str(spec))
    if spec:
        check(spec["h"] >= 40, "3.3 卡片高度 ≥40（4A 规格 min-height）", f"{spec['h']}px")
        check(spec["radius"].startswith("16"), "3.4 卡片圆角 16px", spec["radius"])
        check(spec["top"] >= 8 and spec["top"] <= 20, "3.5 距顶 12px 左右", f"top={spec['top']}")
        check(spec["centerOff"] <= 2, "3.6 水平居中", f"偏移 {spec['centerOff']}px")
        check("gradient" in spec["bg"], "3.7 白面到浅冷灰的渐变底", spec["bg"])
        check(spec["shadow"] >= 2, "3.8 双层阴影", f"{spec['shadow']} 层")
        check(spec["inTopLayer"], "3.9 进入 top layer（popover-open，不与弹窗抢 z-index）", "")
        check(spec["msg"] == "策略已下发", "3.10 主文案正确", str(spec["msg"]))
        check(spec["detail"] and "12 台" in spec["detail"], "3.11 第二行 detail 显示",
              str(spec["detail"]))

    print()
    print("=" * 96)
    print("4. 自动消失与堆叠上限")
    print("=" * 96)
    # success 默认 3200ms
    time.sleep(4.0)
    left = c.js("return document.querySelectorAll('.toast-card').length;")
    check(left == 0, "4.1 到时长后自动消失", f"残留 {left} 张")

    # 连续 5 条：应裁到最多 3 张
    c.js("""
        for (let i = 1; i <= 5; i++) window.__ts.notify.info('并发提示 ' + i);
        return 'ok';
    """)
    time.sleep(1.2)
    stack = c.js("""
        return {dom: document.querySelectorAll('.toast-card').length,
                model: window.__ts.toasts.value.length,
                msgs: [...document.querySelectorAll('.toast-msg')].map(e => e.innerText)};
    """)
    check(stack["model"] <= 3, "4.2 队列模型上限 3 张（MAX_VISIBLE）",
          f"model={stack['model']} dom={stack['dom']}")
    check(stack["dom"] <= 4, "4.3 DOM 残留不超过上限+1（离场动画中的那张）", f"{stack['dom']}")
    check("并发提示 5" in (stack["msgs"] or []), "4.4 最新的那条一定在（裁掉的是最老的）",
          str(stack["msgs"]))
    check("并发提示 1" not in (stack["msgs"] or []), "4.5 最老的那条被裁掉",
          str(stack["msgs"]))

    print()
    print("=" * 96)
    print("5. 长文本 / 操作按钮 / 手动关闭")
    print("=" * 96)
    c.js("window.__ts.clearAll(); return 'ok';")
    time.sleep(0.4)
    long_msg = "采集任务失败：无法连接终端 AGENT-C5A18802691D425F 的 54801 端口，" \
               "已重试 3 次。请检查终端网络与探针存活状态，若持续失败请查看探针日志。"
    c.js(f"window.__ts.notify.error({json.dumps(long_msg, ensure_ascii=False)}, "
         f"{json.dumps('该终端已 47 分钟未上报心跳', ensure_ascii=False)}); return 'ok';")
    time.sleep(0.9)
    wide = c.js("""
        const el = document.querySelector('.toast-card');
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return {w: Math.round(r.width), vw: window.innerWidth,
                left: Math.round(r.left), right: Math.round(r.right),
                over: r.left < -1 || r.right > window.innerWidth + 1,
                clipped: el.scrollWidth > el.clientWidth + 2};
    """)
    check(bool(wide) and not wide["over"], "5.1 长文案不溢出视口", str(wide))
    check(bool(wide) and not wide["clipped"], "5.2 长文案换行而非横向裁切", str(wide))
    # 真正的"长文本挑战"：视口比 max-width 还窄时才可能撑破
    c.js("window.__ts.clearAll(); return 'ok';")
    c.send("Emulation.setDeviceMetricsOverride", width=320, height=640,
           deviceScaleFactor=1, mobile=False)
    time.sleep(0.6)
    c.js(f"window.__ts.notify.error({json.dumps(long_msg, ensure_ascii=False)}); return 'ok';")
    time.sleep(0.9)
    narrow = c.js("""
        const el = document.querySelector('.toast-card');
        if (!el) return null;
        const r = el.getBoundingClientRect();
        return {w: Math.round(r.width), vw: window.innerWidth,
                left: Math.round(r.left), right: Math.round(r.right),
                over: r.left < -1 || r.right > window.innerWidth + 1,
                vScroll: document.documentElement.scrollWidth > window.innerWidth + 1};
    """)
    check(bool(narrow) and not narrow["over"] and not narrow["vScroll"],
          "5.2b 320px 窄屏下长文案仍不横向溢出（max-width 生效）", str(narrow))
    c.send("Emulation.clearDeviceMetricsOverride")
    c.js("window.__ts.clearAll(); return 'ok';")
    time.sleep(0.5)

    c.js("""
        window.__ts.clearAll();
        window.__undone = 0;
        window.__ts.notify.action({type: 'success', message: '已处置 3 条告警',
          action: {label: '撤销', run: () => { window.__undone = 1; }}});
        return 'ok';
    """)
    time.sleep(0.9)
    btn = c.js("return !!document.querySelector('.toast-card .toast-action');")
    check(bool(btn), "5.3 带 action 的 toast 显示操作按钮", "")
    c.click(".toast-card .toast-action")
    time.sleep(0.7)
    undone = c.js("return window.__undone;")
    closed = c.js("return !document.querySelector('.toast-card[class*=is-success] .toast-action');")
    check(undone == 1, "5.4 点按钮真的执行了回调", f"__undone={undone}")
    check(bool(closed), "5.5 执行后自动关闭", "")

    c.js("window.__ts.clearAll(); window.__ts.notify.warning('积压较多，仅显示最近的通知'); return 'ok';")
    time.sleep(0.8)
    c.click(".toast-card .toast-close")
    time.sleep(0.6)
    check(c.js("return document.querySelectorAll('.toast-card').length;") == 0,
          "5.6 点关闭按钮立刻移除", "")

    print()
    print("=" * 96)
    print("6. 降级：容器未挂载时必须退回 ElMessage")
    print("=" * 96)
    c.js("window.__ts.clearAll(); window.__ts.mounted.value = false; return 'ok';")
    try:
        r = c.js("""
            try { const id = window.__ts.notify.error('降级验证：容器不存在'); return {ok: true, id}; }
            catch (e) { return {ok: false, err: String(e).slice(0, 200)}; }
        """)
        check(bool(r and r.get("ok")), "6.1 容器未挂载时调用不抛错", str(r))
        check(bool(r) and r.get("id") == -1, "6.2 返回 -1 表示走了降级分支", str(r))
        el = poll(c, "!!document.querySelector('.el-message')", timeout=6)
        check(bool(el), "6.3 确实出现了 ElMessage（全站提示没有断）", "")
        txt = c.text(".el-message")
        check("降级验证" in (txt or ""), "6.4 降级文案正确", str(txt)[:60])
    finally:
        c.js("window.__ts.mounted.value = true; return 'ok';")
        # 清掉 ElMessage，避免遮挡后续截图
        c.js("""
            document.querySelectorAll('.el-message').forEach(e => e.remove());
            window.__ts.clearAll(); return 'ok';
        """)

    print()
    print("=" * 96)
    print("7. reduced-motion：保留状态变化，不做位移与模糊")
    print("=" * 96)
    c.send("Emulation.setEmulatedMedia",
           features=[{"name": "prefers-reduced-motion", "value": "reduce"}])
    time.sleep(0.3)
    c.js("window.__ts.clearAll(); window.__ts.notify.success('无障碍验证'); return 'ok';")
    time.sleep(0.45)
    rm = c.js("""
        const el = document.querySelector('.toast-card');
        if (!el) return null;
        const cs = getComputedStyle(el);
        return {visible: el.getBoundingClientRect().height > 0,
                opacity: cs.opacity,
                anim: cs.animationName,
                duration: cs.transitionDuration};
    """)
    check(bool(rm and rm["visible"]), "7.1 reduced-motion 下 toast 仍然可见", str(rm))
    check(bool(rm) and float(rm["opacity"]) > 0.9, "7.2 可见度不受动效削减影响",
          str(rm and rm["opacity"]))
    c.send("Emulation.setEmulatedMedia", features=[])
    c.js("window.__ts.clearAll(); return 'ok';")

    print()
    print("=" * 96)
    print("8. 与既有弹窗共存：带按钮的 toast 必须等 modal 关闭")
    print("=" * 96)
    c.js("window.__ts.clearAll(); return 'ok';")
    time.sleep(0.4)

    # 造一个 .el-overlay（与 Element Plus 弹窗同一结构）。这里不真的打开页面上的
    # 编辑弹窗，是为了让这条断言只依赖 toastStore 的判据，不受某个页面 DOM 细节影响。
    c.js("""
        document.querySelectorAll('#__fake_modal').forEach(e => e.remove());
        const ov = document.createElement('div');
        ov.id = '__fake_modal';
        ov.className = 'el-overlay';
        ov.style.cssText = 'position:fixed;inset:0;z-index:2004';
        document.body.appendChild(ov);
        return 'ok';
    """)
    time.sleep(0.3)
    r = c.js("""
        window.__undone2 = 0;
        const id = window.__ts.notify.action({type:'success', message:'弹窗内提示',
          action:{label:'撤销', run(){ window.__undone2 = 1; }}});
        await new Promise(r => setTimeout(r, 700));
        return {id, cards: document.querySelectorAll('.toast-card').length};
    """)
    check(bool(r) and r["cards"] == 0,
          "8.2 弹窗打开时，带按钮的 toast 不渲染（避免压住弹窗被误点）", str(r))
    check(bool(r) and r["id"] == -1, "8.3 返回 -1 表示已排队（不是静默丢弃）", str(r))

    # 关闭弹窗 → 排队项放行
    c.js("""
        const ov = document.getElementById('__fake_modal');
        if (ov) ov.remove();
        return 'ok';
    """)
    released = poll(c, "document.querySelectorAll('.toast-card').length > 0", timeout=6)
    check(bool(released), "8.4 弹窗关闭后排队中的 toast 自动放出", "")
    msg = c.text(".toast-msg")
    check("弹窗内提示" in (msg or ""), "8.5 放出的就是刚才排队的那条", str(msg))
    c.click(".toast-card .toast-action")
    time.sleep(0.5)
    check(c.js("return window.__undone2;") == 1, "8.6 放出的 toast 按钮仍可用", "")

    c.js("window.__ts.clearAll(); return 'ok';")
    time.sleep(0.3)

    # 纯状态型 toast 不受影响：它没有可点的东西，压在上面也不会误触
    c.js("""
        document.querySelectorAll('#__fake_modal').forEach(e => e.remove());
        const ov = document.createElement('div');
        ov.id = '__fake_modal'; ov.className = 'el-overlay';
        ov.style.cssText = 'position:fixed;inset:0;z-index:2004';
        document.body.appendChild(ov);
        window.__ts.notify.success('状态型提示应立即出现');
        await new Promise(r => setTimeout(r, 600));
        return 'ok';
    """)
    got = c.js("return document.querySelectorAll('.toast-card').length;")
    check(got >= 1, "8.7 无按钮的状态型 toast 不受弹窗影响（照常立即出现）", f"{got} 张")
    c.js("""
        document.getElementById('__fake_modal')?.remove();
        window.__ts.clearAll(); return 'ok';
    """)
    time.sleep(0.3)

    print()
    print("=" * 96)
    print("9. 通知面板打开时的滚动锁")
    print("=" * 96)
    c.click(".notice-bell")
    poll(c, "!!document.querySelector('.notice-panel')")
    locked = c.js("return document.body.style.overflow;")
    check(locked == "hidden", "9.1 面板打开时锁住背景滚动", str(locked))
    both = c.js("""
        const t = document.querySelector('.toast-card');
        const host = document.querySelector('.toast-host');
        return {panelOpen: !!document.querySelector('.notice-panel'),
                hostPopover: !!(host && host.matches(':popover-open'))};
    """)
    check(bool(both and both["panelOpen"]), "9.2 面板与 toast 容器并存不冲突", str(both))
    c.js("""
        const ov = document.querySelector('.notice-overlay');
        if (ov) ov.click();
        return 'ok';
    """)
    time.sleep(0.4)
    check(c.js("return document.body.style.overflow || '(empty)';") in ("(empty)", ""),
          "9.3 关闭后滚动恢复（不残留 hidden）", "")

    print()
    print("=" * 96)
    print("10. 控制台干净")
    print("=" * 96)
    errs = c.console_errors() or []
    real = [e for e in errs if "ResizeObserver" not in str(e)]
    check(len(real) == 0, "10.1 全程无未捕获异常 / 未处理的 Promise 拒绝", str(real[:3]))

    c.close()
    return 0


if __name__ == "__main__":
    try:
        rc = run()
    except Exception as e:  # noqa: BLE001
        import traceback
        traceback.print_exc()
        rc = 1

    print()
    print("=" * 96)
    print(f"通过 {passed} 项，失败 {len(failed)} 项，已知缺口 {len(notes)} 项")
    if failed:
        for f in failed:
            print(f"  FAIL  {f}")
    if notes:
        print("以下是用户要求里有、当前实现尚未覆盖的部分：")
        for n in notes:
            print(f"  NOTE  {n}")
    print("=" * 96)
    sys.exit(1 if failed else 0)
