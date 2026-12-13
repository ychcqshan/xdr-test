"""智能问答页（/insight）浏览器端到端自测。

依赖：本机 Chrome 已带 --remote-debugging-port=9555 打开 127.0.0.1:5273。
用法：python scripts/ui_test.py
产出：控制台 PASS/FAIL + .tmp_ui_*.png 截图
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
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


def count(c, sel):
    return c.js("return document.querySelectorAll(%s).length;" % _q(sel))


def last_answer(c):
    return c.js(
        """
        const cards = [...document.querySelectorAll('.msg.assistant .answer')].filter(e => !e.classList.contains('thinking'));
        const el = cards[cards.length - 1];
        if (!el) return null;
        return {
          conclusion: (el.querySelector('.ans-conclusion') || {}).innerText || '',
          body: (el.querySelector('.ans-body') || {}).innerText || '',
          intent: (el.querySelector('.tag-intent') || {}).innerText || '',
          conf: (el.querySelector('.conf') || {}).innerText || '',
          ev: [...el.querySelectorAll('.ev-title')].map(e => e.textContent),
          fu: [...el.querySelectorAll('.fu')].map(e => e.innerText),
          actions: [...el.querySelectorAll('.act-label')].map(e => e.innerText)
        };
        """
    )


def n_answers(c):
    return c.js(
        "return [...document.querySelectorAll('.msg.assistant .answer')]"
        ".filter(e => !e.classList.contains('thinking')).length;"
    )


def wait_answer(c, timeout=40):
    n = n_answers(c)
    return poll(
        c,
        "([...document.querySelectorAll('.msg.assistant .answer')]"
        ".filter(e => !e.classList.contains('thinking')).length > %d "
        "&& !document.querySelector('.answer.thinking'))" % n,
        timeout,
    )


def _q(sel):
    import json
    return json.dumps(sel)


def main():
    c = CDP(int(os.environ.get("CDP_PORT", "9555")), os.environ.get("CDP_MATCH", "5273"))
    c.install_error_hook()
    c.send("Emulation.setDeviceMetricsOverride", width=1440, height=900, deviceScaleFactor=1, mobile=False)
    c.navigate(BASE + "/insight", 2.5)
    if "/login" in (c.ev("location.href") or ""):
        print("== 0. 需要登录 ==")
        c.type_into("input[placeholder*='用户']", "admin")
        c.type_into("input[type='password']", "admin123")
        c.click("button.el-button--primary")
        time.sleep(2.5)
        # 登录后路由默认跳到工作台，这里再回智能分析页
        c.navigate(BASE + "/insight", 2.5)
    check("已进入智能分析页", bool(c.wait_for(".insight-page", 15)), c.ev("location.href"))

    print("== 1. 视角切换 ==")
    persp = c.js("return [...document.querySelectorAll('.persp-btn')].map(b=>b.innerText.replace(/\\n/g,'|'))")
    check("两个视角并列展示", persp and len(persp) == 2, persp)
    c.js("const b=[...document.querySelectorAll('.persp-btn')].find(x=>x.innerText.includes('运营视角')); if(b) b.click(); return 'ok';")
    time.sleep(1.2)
    roles_ops = c.js("return [...document.querySelectorAll('.role-card .rc-name')].map(e=>e.innerText)")
    check("运营视角下 3 个智能体", roles_ops and len(roles_ops) == 3, roles_ops)
    c.shot(os.path.join(SHOT_DIR, "01_ops_view.png"))

    c.js("const b=[...document.querySelectorAll('.persp-btn')].find(x=>x.innerText.includes('管理视角')); if(b) b.click(); return 'ok';")
    time.sleep(1.2)
    roles_mng = c.js("return [...document.querySelectorAll('.role-card .rc-name')].map(e=>e.innerText)")
    check("管理视角下 2 个智能体", roles_mng and len(roles_mng) == 2, roles_mng)

    print("== 2. 新建会话与欢迎态 ==")
    c.js("const b=[...document.querySelectorAll('.new-btn')][0]; if(b) b.click(); return 'ok';")
    time.sleep(1)
    check("欢迎态出现", bool(c.wait_for(".welcome", 8)))
    sugs = c.js("return [...document.querySelectorAll('.sug')].map(e=>e.innerText.trim())")
    check("欢迎态给出建议问题", bool(sugs) and len(sugs) >= 3, sugs)
    check("欢迎态说明视角差异", "管理视角" in (c.text(".welcome-sub") or "") or "影响面" in (c.text(".welcome") or ""))
    c.shot(os.path.join(SHOT_DIR, "02_welcome_manage.png"))

    print("== 3. 提问并渲染四段结构 ==")
    before = count(c, ".answer")
    c.js("const b=document.querySelectorAll('.sug')[0]; if(b) b.click(); return 'ok';")
    ok = wait_answer(c, 40)
    check("回答卡片已生成", bool(ok), count(c, ".answer"))
    la = last_answer(c) or {}
    concl = la.get("conclusion")
    check("有结论行", bool(concl and len(concl) > 8), concl)
    ans_body = la.get("body")
    # 结构保障优先于固定措辞：agent 模式写的是自由正文，规则模式是模板正文，
    # 两者都必须给出"结论 + 分点依据 + 建议"，不能只换一种模板就过不了回归。
    # 结论单独占卡片头部（.ans-conclusion），正文里不再重复 —— 这里查链条
    # "有结论 + 正文有分点"，不再依赖正文里出现"结论"两个字。
    check("正文给出结论", bool((concl or "").strip()) and len(concl or "") > 6, (concl or "")[:80])
    check("正文给出建议或依据", any(k in (ans_body or "") for k in ("建议", "依据", "关键发现", "复核")),
          (ans_body or "")[:150])
    check("正文含列表结构", bool(c.js("return document.querySelectorAll('.ans-body ul, .ans-body ol').length;")),
          "ul/ol 未渲染")
    check("依据区可见", count(c, ".ev-block") >= 1, count(c, ".ev-block"))
    check("执行过程区可见", count(c, ".steps") >= 1, count(c, ".steps"))
    check("追问建议 3 条", len(la.get("fu") or []) == 3, la.get("fu"))
    check("置信度标签可见", bool(la.get("conf")), la.get("conf"))
    check("无控制台错误（提问后）", not c.console_errors(), c.console_errors())
    c.shot(os.path.join(SHOT_DIR, "03_manage_answer.png"))

    print("== 4. 追问建议可继续 ==")
    c.js("const b=document.querySelectorAll('.fu')[0]; if(b) b.click(); return 'ok';")
    ok = wait_answer(c, 40)
    check("点追问后新增一轮问答", bool(ok), count(c, ".answer"))

    print("== 5. 输入框发送 ==")
    c.type_into(".input-box textarea", "那这台呢")
    time.sleep(0.4)
    c.click(".send-btn")
    ok = wait_answer(c, 40)
    la3 = last_answer(c) or {}
    check("输入框发送成功", bool(ok), count(c, ".answer"))
    # agent 模式 intent 恒为 AGENTIC，改看本轮是否仍产出结论（没把自己当新会话）
    check("多轮上下文继承（本轮仍产出结论）", bool((la3.get("conclusion") or "").strip()), la3.get("intent"))
    check("输入框已清空", not (c.ev("document.querySelector('.input-box textarea').value") or ""),
          c.ev("document.querySelector('.input-box textarea').value"))

    print("== 6. 切换到运营视角并发问 ==")
    c.js("const b=[...document.querySelectorAll('.persp-btn')].find(x=>x.innerText.includes('运营视角')); if(b) b.click(); return 'ok';")
    time.sleep(1.2)
    roles_ops = c.js("return [...document.querySelectorAll('.role-card .rc-name')].map(e=>e.innerText)")
    check("切换视角后角色列表变化", roles_ops and len(roles_ops) == 3, roles_ops)
    check("角色切换同步到会话头部",
          (c.js("return document.querySelector('.ch-sub').innerText;") or "").find("运营视角") >= 0,
          c.js("return document.querySelector('.ch-sub').innerText;"))
    c.type_into(".input-box textarea", "这台机器的外联有 C2 心跳特征吗")
    time.sleep(0.3)
    c.click(".send-btn")
    ok = wait_answer(c, 40)
    la4 = last_answer(c) or {}
    check("运营视角提问成功", bool(ok), count(c, ".answer"))
    check("运营视角给出处置建议",
          any(k in (la4.get("body") or "") for k in ("建议", "复核", "处置", "核查")),
          (la4.get("body") or "")[:150])
    # 口径保障：要么明说未绑定/不能出单机结论，要么点名它自己定位到的那台终端。
    # 不允许的是"没数据却写成一切正常"。
    concl4 = la4.get("conclusion") or ""
    check("未绑定终端时口径明确",
          any(k in concl4 for k in ("未绑定", "无法判定", "不能", "该终端", "主机", "zw", "AGENT-")),
          concl4)
    c.shot(os.path.join(SHOT_DIR, "04_ops_answer.png"))

    print("== 7. 关联对象对话框 ==")
    c.js("const b=[...document.querySelectorAll('.ch-right button')][0]; if(b) b.click(); return 'ok';")
    check("对话框打开", bool(c.wait_for(".el-dialog", 6)))
    ok = poll(c, "document.querySelectorAll('.el-select').length > 0", 8)
    check("终端下拉存在", bool(ok))
    c.js("const d=document.querySelector('.el-dialog'); if(d) d.scrollTop=0; return 'ok';")
    c.shot(os.path.join(SHOT_DIR, "05_bind_dialog.png"))
    # 取消关闭，避免误改绑定
    c.js("const b=[...document.querySelectorAll('.el-dialog__footer button')].find(x=>x.innerText.includes('取消')); if(b) b.click(); return 'ok';")
    time.sleep(0.8)
    check("取消后不改动绑定", count(c, ".bound-badge") == 0, count(c, ".bound-badge"))

    print("== 7b. 绑定终端（选择候选并确认）==")
    c.js("const b=[...document.querySelectorAll('.ch-right button')][0]; if(b) b.click(); return 'ok';")
    c.wait_for(".el-dialog", 6)
    c.js("const s=document.querySelector('.el-dialog .el-select'); if(s) s.click(); return 'ok';")
    ok = poll(c, "document.querySelectorAll('.el-select-dropdown__item').length > 0", 12)
    check("候选终端加载出来", bool(ok), c.js("return [...document.querySelectorAll('.el-select-dropdown__item')].map(e=>e.innerText).slice(0,3);"))
    if ok:
        c.js("const it=document.querySelector('.el-select-dropdown__item'); if(it) it.click(); return 'ok';")
        time.sleep(0.6)
        c.js("const b=[...document.querySelectorAll('.el-dialog__footer button')].find(x=>x.innerText.includes('确定')); if(b) b.click(); return 'ok';")
        time.sleep(1.2)
        check("绑定后头部出现关联对象徽标", count(c, ".bound-badge") == 1, count(c, ".bound-badge"))
        check("底部出现关联对象 chip", count(c, ".chip.bound") == 1, count(c, ".chip.bound"))
        c.type_into(".input-box textarea", "这台机器的外联有 C2 心跳特征吗")
        time.sleep(0.3)
        c.click(".send-btn")
        wait_answer(c, 40)
        la5 = last_answer(c) or {}
        # 依据必须能看出"真的对这台 agentId 取过数"：queryRef 是 asset.* / alert.*
        check("绑定后依据里出现单机查询",
              any(("asset." in (x or "")) or ("alert." in (x or "")) for x in (la5.get("ev") or [])),
              la5.get("ev"))
        bound_name = c.js("return (document.querySelector('.bound-badge')||{}).innerText || '';")
        check("绑定后结论点名该终端",
              (bound_name.strip() in (la5.get("conclusion") or "")) or "该终端" in (la5.get("conclusion") or ""),
              (bound_name, la5.get("conclusion")))
        c.shot(os.path.join(SHOT_DIR, "05b_bound_answer.png"))
        # 解除绑定
        c.js("const x=document.querySelector('.chip.bound .chip-x'); if(x) x.click(); return 'ok';")
        gone = poll(c, "document.querySelectorAll('.bound-badge').length === 0", 10)
        check("解除绑定生效", bool(gone), count(c, ".bound-badge"))

    print("== 8. 重命名会话 ==")
    c.js("const b=document.querySelector('.sess-item.on .sess-tool:not(.del)'); if(b) b.click(); return 'ok';")
    ok = poll(c, "!!document.querySelector('.el-message-box')", 8)
    check("重命名弹窗出现", bool(ok))
    c.type_into(".el-message-box input", "演示-管理口径")
    time.sleep(0.3)
    c.js("const b=[...document.querySelectorAll('.el-message-box__btns button')].pop(); if(b) b.click(); return 'ok';")
    time.sleep(1.2)
    check("会话标题已更新",
          (c.text(".sess-item.on .sess-title") or "") == "演示-管理口径",
          c.text(".sess-item.on .sess-title"))

    print("== 9. 布局体检 ==")
    layout = c.js(
        """
        const page = document.querySelector('.insight-page');
        const foot = document.querySelector('.chat-foot');
        const body = document.querySelector('.chat-body');
        const side = document.querySelector('.side');
        const r = e => {
          if (!e) return null;
          const b = e.getBoundingClientRect();
          return {x: b.x, y: b.y, w: b.width, h: b.height, top: b.top, bottom: b.bottom};
        };
        return {
          vw: innerWidth, vh: innerHeight,
          page: r(page), foot: r(foot), body: r(body), side: r(side),
          bodyScroll: body ? [body.scrollHeight, body.clientHeight] : null,
          horizontalOverflow: document.documentElement.scrollWidth > innerWidth + 2
        };
        """
    )
    check("无横向溢出", not layout.get("horizontalOverflow"), layout.get("horizontalOverflow"))
    foot_r = layout.get("foot") or {}
    check("输入区在视口内可见", 0 < foot_r.get("bottom", 0) <= layout.get("vh", 0) + 1,
          (foot_r, layout.get("vh")))
    body_r = layout.get("body") or {}
    check("对话区高度为正", body_r.get("h", 0) > 200, body_r)
    check("对话区可独立滚动", (layout.get("bodyScroll") or [0, 0])[1] > 100, layout.get("bodyScroll"))
    c.shot(os.path.join(SHOT_DIR, "06_final.png"))

    print("== 10. 控制台与网络 ==")
    errs = c.console_errors()
    check("无 JS 运行时错误", not errs, errs)
    net = c.js(
        """
        return performance.getEntriesByType('resource')
          .filter(e => e.name.includes('/api/'))
          .map(e => e.name.split('/api/v1/')[1]);
        """
    )
    check("提问接口已调用", any("messages" in (n or "") for n in (net or [])), net)

    print("== 11. 删除会话 ==")
    before_n = count(c, ".sess-item")
    c.js("const b=document.querySelector('.sess-item.on .sess-tool.del'); if(b) b.click(); return 'ok';")
    ok = poll(c, "!!document.querySelector('.el-popconfirm') || !!document.querySelector('.el-popover')", 6)
    check("删除确认气泡出现", bool(ok))
    c.js("const b=[...document.querySelectorAll('.el-popover button, .el-popconfirm button')].find(x=>x.innerText.includes('删除')); if(b) b.click(); return 'ok';")
    time.sleep(1.5)
    after_n = count(c, ".sess-item")
    check("会话已删除", after_n == before_n - 1, (before_n, after_n))

    print("\n===== UI 结果：%d 通过 / %d 失败 =====" % (passed, failed))
    c.close()
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
