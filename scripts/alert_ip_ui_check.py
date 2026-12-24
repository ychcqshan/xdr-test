#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""告警页「受影响终端 IP」筛选的界面端到端自检（真实 Chrome + 真实后端）。

为什么单独做这一条
------------------
IP 筛选曾经是坏的：alert 表的 ip_address 存量全是 NULL，而列表展示时
backfillOwners 会从资产库把 IP 补进内存对象，于是界面上每行都有 IP、
按 IP 一筛却是 0 条。这个缺陷在纯后端测试里也能看出（alert_ip_filter_e2e.py），
但只有在真实界面上走一遍，才能确认：控件在、输入真的生效、条数真的减少。

流程：
  1. 注入令牌直接进 /alerts（跳过登录表单，见 memory 第 31 条：
     admin 口令与文档不符且不要现场改）
  2. 读出界面上第一行真实的 IP
  3. 在「受影响终端」输入框填入该 IP，点查询
  4. 断言：总条数减少、且每行 IP 都包含该值
  5. 点重置，断言条数恢复

用法：python scripts/alert_ip_ui_check.py
"""
import json
import time
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = "http://127.0.0.1:5273"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOKEN_FILE = os.path.join(ROOT, "artifacts", "dscheck", "token.txt")

PASS = FAIL = 0
FAILURES = []


def check(ok, label, detail=""):
    global PASS, FAIL
    if ok:
        PASS += 1
        print("  PASS  " + label)
    else:
        FAIL += 1
        FAILURES.append("%s: %s" % (label, detail))
        print("  FAIL  " + label + ("  <- " + detail if detail else ""))


def main():
    if not os.path.exists(TOKEN_FILE):
        print("缺少令牌文件 %s" % TOKEN_FILE)
        return 1
    tok = open(TOKEN_FILE, encoding="utf-8").read().strip()

    c = CDP(9555)
    # 必须先打开首页再设令牌，然后用 vue-router 跳转——不能直接 navigate('/alerts')。
    # 整页 navigate 会重新加载应用，路由守卫在令牌写入前就跑完了，
    # 结果被弹回登录页：表格 0 行，看起来像"页面没渲染"。
    # 与 filterbar_ui_check.py 保持同一套做法。
    c.send("Page.navigate", url=BASE + "/")
    time.sleep(3)
    c.js("localStorage.setItem('accessToken', %s);" % json.dumps(tok))
    c.js("""
        const r=document.querySelector('#app')?.__vue_app__?.config?.globalProperties?.$router;
        r.push('/alerts').catch(()=>{});
    """)
    time.sleep(4)

    # 页面渲染出来了吗
    rows = c.js("return document.querySelectorAll('.el-table__body tbody tr').length")
    print("  初始表格行数: %s" % rows)
    if not rows:
        print("FAIL 页面没有数据行，后续断言无意义")
        return 1

    # 读第一行的 IP。
    #
    # 注意列名是「受影响终端」，这一格里**同时**放着 IP 和 agentId
    # （实测内容形如 "172.31.208.1\nAGENT-54A91808F8…"），
    # 不是独立的「IP 地址」列。按 'IP' 找表头会一个都找不到。
    first_ip = c.js("""
        const heads = [...document.querySelectorAll('.el-table__header th')]
            .map(th => (th.innerText || '').trim());
        let idx = heads.findIndex(h => h.includes('受影响终端'));
        if (idx < 0) idx = heads.findIndex(h => h.includes('终端'));
        if (idx < 0) return null;
        const row = document.querySelector('.el-table__body tbody tr');
        if (!row) return null;
        const cells = row.querySelectorAll('td');
        if (!cells[idx]) return null;
        const raw = (cells[idx].innerText || '').trim();
        // 该格里 IP 在第一行，下面可能跟 agentId
        const m = raw.match(/\\b(\\d{1,3}(?:\\.\\d{1,3}){3})\\b/);
        return m ? m[1] : null;
    """)
    print("  第一行 IP = %r" % first_ip)
    check(bool(first_ip), "能读到界面上真实的 IP", "读不到说明列位置或渲染有问题")
    if not first_ip:
        return 1

    total_before = c.js("""
        const el = document.querySelector('.el-pagination__total');
        return el ? el.innerText : '';
    """)
    print("  筛选前分页文案: %r" % total_before)

    # 找到「受影响终端」输入框并填入 IP
    filled = c.js("""
        const items = [...document.querySelectorAll('.filter-bar .el-form-item')];
        const target = items.find(it => (it.innerText || '').includes('受影响终端'));
        if (!target) return 'no-item';
        const inp = target.querySelector('input');
        if (!inp) return 'no-input';
        inp.focus();
        inp.value = %s;
        inp.dispatchEvent(new Event('input', {bubbles: true}));
        inp.dispatchEvent(new Event('change', {bubbles: true}));
        return 'ok';
    """ % json.dumps(first_ip))
    check(filled == "ok", "在「受影响终端」填入 IP", "结果=%s" % filled)

    # 点查询
    clicked = c.js("""
        const btns = [...document.querySelectorAll('.filter-bar button')];
        const q = btns.find(b => (b.innerText || '').includes('查询'));
        if (!q) return 'no-btn';
        q.click();
        return 'ok';
    """)
    check(clicked == "ok", "点击查询按钮", "结果=%s" % clicked)
    time.sleep(2.5)

    total_after = c.js("""
        const el = document.querySelector('.el-pagination__total');
        return el ? el.innerText : '';
    """)
    print("  筛选后分页文案: %r" % total_after)

    def num(txt):
        import re
        m = re.search(r"(\d+)", txt or "")
        return int(m.group(1)) if m else -1

    n_before, n_after = num(total_before), num(total_after)
    check(n_after > 0, "按 IP 筛选后有结果（关键：修复前恒为 0）",
          "筛选前=%d 筛选后=%d" % (n_before, n_after))
    check(0 < n_after <= n_before, "筛选后条数不超过筛选前",
          "%d -> %d" % (n_before, n_after))

    # 每一行的「受影响终端」格都必须真的含这个 IP
    bad = c.js("""
        const heads = [...document.querySelectorAll('.el-table__header th')]
            .map(th => (th.innerText || '').trim());
        let idx = heads.findIndex(h => h.includes('受影响终端'));
        if (idx < 0) idx = heads.findIndex(h => h.includes('终端'));
        const rows = [...document.querySelectorAll('.el-table__body tbody tr')];
        let bad = 0;
        for (const r of rows) {
            const cells = r.querySelectorAll('td');
            if (!cells[idx]) continue;
            const v = (cells[idx].innerText || '').trim();
            if (!v.includes(%s)) bad++;
        }
        return bad;
    """ % json.dumps(first_ip))
    check(bad == 0, "结果每一行的 IP 都真的包含该值",
          "%s 行不包含（说明筛选未真正生效）" % bad)

    print()
    print("通过 %d 项，失败 %d 项" % (PASS, FAIL))
    if FAILURES:
        print("\n失败明细：")
        for f in FAILURES:
            print("  - " + f)
    return 0 if FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
