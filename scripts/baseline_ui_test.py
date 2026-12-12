#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""基线页验收截图：确认列表能看到真实基线、学习态展示、定义基线弹窗能选终端"""
import base64
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get('UI_BASE', 'http://127.0.0.1:5273')
OUT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), '.tmp_shots')
os.makedirs(OUT, exist_ok=True)


def wait(c, expr, timeout=25):
    end = time.time() + timeout
    while time.time() < end:
        if c.js('return !!(%s);' % expr):
            return True
        time.sleep(0.4)
    return False


def main():
    port = int(os.environ.get('CDP_PORT', '9555'))
    match = os.environ.get('CDP_MATCH', '5273')
    c = CDP(port=port, url_contains=match)

    c.navigate(BASE + '/login', 2)
    if wait(c, "document.querySelector('input')"):
        c.js("""
            const ins = document.querySelectorAll('input');
            const set = (el, v) => {
                const s = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
                s.call(el, v); el.dispatchEvent(new Event('input', {bubbles:true}));
            };
            set(ins[0], 'admin'); set(ins[1], 'admin123');
            const btn = [...document.querySelectorAll('button')].find(b => (b.innerText||'').includes('登录'));
            if (btn) btn.click();
        """)
        time.sleep(3)

    c.navigate(BASE + '/baselines?t=%d' % int(time.time()), 3)
    wait(c, "document.querySelector('.el-table__row')", 30)
    time.sleep(1.5)

    info = c.js("""
        return (() => {
            const rows = [...document.querySelectorAll('.el-table__row')];
            const cells = rows.slice(0, 3).map(r => [...r.querySelectorAll('td')].map(td => (td.innerText||'').trim().slice(0,40)));
            const badge = document.querySelector('.count-badge');
            const stat = [...document.querySelectorAll('.stat-card')].map(s => (s.innerText||'').replace(/\\n/g,' '));
            return {rows: rows.length, cells, badge: badge ? badge.innerText : '', stat};
        })()
    """)
    print('[list] %s' % json.dumps(info, ensure_ascii=False)[:600])

    c.shot(os.path.join(OUT, 'v211_baseline_list.png'))

    # 打开「定义新基线」，检查终端下拉是否来自资产清单
    c.js("""
        (() => {
            const btn = [...document.querySelectorAll('button')].find(b => (b.innerText||'').includes('定义新基线'));
            if (btn) btn.click();
        })()
    """)
    time.sleep(1.5)
    dlg = c.js("""
        return (() => {
            const d = document.querySelector('.el-dialog__body .create-baseline-body');
            if (!d) return {opened:false};
            const sel = document.querySelector('.el-dialog .el-select');
            return {opened:true, hasSelect: !!sel, text: (d.innerText||'').replace(/\\n/g,' ').slice(0,220)};
        })()
    """)
    print('[dialog] %s' % json.dumps(dlg, ensure_ascii=False))
    c.shot(os.path.join(OUT, 'v211_baseline_create.png'))

    # 展开下拉，数选项
    if dlg.get('hasSelect'):
        c.js("document.querySelector('.el-dialog .el-select__wrapper').click()")
        time.sleep(1.2)
        cnt = c.js("return document.querySelectorAll('.el-select-dropdown__item').length;")
        print('[options] %s' % cnt)
        c.shot(os.path.join(OUT, 'v211_baseline_options.png'))

    return 0


if __name__ == '__main__':
    sys.exit(main())
