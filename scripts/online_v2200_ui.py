#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""线上 UI 实测：用本机 Chrome 打开真实公网地址，走完登录 + 告警页「按事件」详情全链路。

与本地回归的区别：这里打的是**线上**，验的是"部署后用户真正看到的东西"。
所以按钮、弹窗、徽标都必须从真实 DOM 里读，不能再用接口数据反推。
"""
import json
import sys
import time

sys.path.insert(0, r'E:\project\xdr-test-workbuddy\scripts')
from cdp import CDP  # noqa: E402

BASE = 'http://111.229.201.185'
PASS = FAIL = 0
FAILURES = []


def check(ok, label, detail=''):
    global PASS, FAIL
    if ok:
        PASS += 1
        print('  PASS  ' + label)
    else:
        FAIL += 1
        FAILURES.append('%s: %s' % (label, detail))
        print('  FAIL  ' + label + (('  <- ' + detail) if detail else ''))


def ev(c, expr):
    return c.ev(expr)


def wait_until(c, expr, timeout=25, interval=0.4):
    end = time.time() + timeout
    while time.time() < end:
        try:
            if ev(c, expr):
                return True
        except Exception:
            pass
        time.sleep(interval)
    return False


def main():
    c = CDP(port=9555, url_contains='111.229.201.185')
    # Chrome 窗口在后台时 visibilityState=hidden，rAF 被完全挂起，
    # 而 AppLayout 的路由过渡用 <transition mode="out-in"> 靠 rAF 推进，
    # 于是 DOM 已渲染却停在 page-fade-enter-from(opacity:0)，看着像"没渲染"。
    c.send('Emulation.setFocusEmulationEnabled', enabled=True)
    c.send('Emulation.setDeviceMetricsOverride', width=1440, height=900,
           deviceScaleFactor=1, mobile=False)

    print('=' * 72)
    print('1. 线上登录')
    print('=' * 72)
    # 必须先清令牌再进 /login：路由守卫看到残留 accessToken 会直接重定向到
    # /dashboard，此时表单根本不存在，后面所有断言都会莫名其妙地挂掉。
    ev(c, "(()=>{localStorage.clear();return 'cleared'})()")
    c.navigate(BASE + '/login', wait=2.5)
    url = ev(c, 'location.href')
    check('login' in (url or ''), '到达线上登录页', url)

    # 真实填表登录（不复用本地令牌：线上 jwt.secret 不同，本地签的令牌无效）
    filled = ev(c, """
    (() => {
      const ins = [...document.querySelectorAll('input')];
      const u = ins.find(i => /user|账号|登录/.test(i.placeholder || '') || i.type === 'text');
      const p = ins.find(i => i.type === 'password');
      if (!u || !p) return 'no-input';
      const set = (el, v) => {
        const d = Object.getOwnPropertyDescriptor(el.__proto__, 'value');
        d.set.call(el, v);
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
      };
      set(u, 'admin'); set(p, 'admin123');
      return 'ok';
    })()
    """)
    check(filled == 'ok', '登录表单已填写', str(filled))

    ev(c, """
    (() => {
      // 线上按钮文案是「安全登入系统」——是「登入」不是「登录」。
      // 早先只匹配「登录」两字，导致按钮从未被点到，却被当成"登录接口失败"排查了很久。
      const b = [...document.querySelectorAll('button')]
        .find(x => /登入|登录|登\\s*录/.test(x.innerText || ''));
      if (b) b.click();
    })()
    """)
    ok = wait_until(c, "!!localStorage.getItem('accessToken')", timeout=25)
    check(ok, '登录成功并拿到令牌', 'localStorage 无 accessToken')
    if not ok:
        print('  后续用例跳过')
        c.close()
        return 1
    # 登录成功后有「认证成功，正在进入工作台」的过渡动画，等路由真正落下再走
    wait_until(c, "location.pathname !== '/login'", timeout=15)

    print()
    print('=' * 72)
    print('2. 进入告警页并切到「按事件」')
    print('=' * 72)
    nav = ev(c, """
    (() => {
      const app = document.querySelector('#app');
      const r = app && app.__vue_app__ && app.__vue_app__.config.globalProperties.$router;
      if (!r) return 'no-router';
      r.push('/alerts').catch(() => {});
      return 'pushed';
    })()
    """)
    check(nav == 'pushed', 'SPA 路由跳转到 /alerts', str(nav))
    time.sleep(4)

    ok = wait_until(c, "document.querySelectorAll('.el-table__body tr').length > 0", timeout=25)
    check(ok, '告警列表渲染出数据行')

    # 切到「按事件」视图
    switched = ev(c, """
    (() => {
      const t = [...document.querySelectorAll('.el-radio-button, .view-switch button, .el-segmented__item')]
        .find(x => /按事件|事件/.test(x.innerText || ''));
      if (!t) return 'no-switch';
      t.click();
      return 'clicked:' + (t.innerText || '').trim();
    })()
    """)
    print('  视图切换结果: %s' % switched)
    ok = wait_until(c, """
    (() => {
      const rows = document.querySelectorAll('.el-table__body tr').length;
      return rows > 0 && !!document.querySelector('.occur-badge');
    })()
    """, timeout=30)
    check(ok, '归并视图加载完成（出现次数徽标 + 数据行）')

    print()
    print('=' * 72)
    print('3. 打开事件详情，验证汇总与明细')
    print('=' * 72)
    clicked = ev(c, """
    (() => {
      // 先把第一行的「出现次数」记下来，弹窗里的「累计发生」必须与它相等。
      // 这是"列表和详情是否同一口径"最直接的证据，比只看有没有数字强得多。
      const rows = [...document.querySelectorAll('.el-table__body tr')];
      for (const tr of rows) {
        const b = [...tr.querySelectorAll('button')].find(x => /详情/.test(x.innerText || ''));
        if (b) {
          const badge = tr.querySelector('.occur-badge');
          window.__rowOccur = badge ? badge.innerText.trim() : null;
          b.click();
          return 'clicked';
        }
      }
      return 'no-btn';
    })()
    """)
    check(clicked == 'clicked', '点击归并行的「详情」', str(clicked))

    ok = wait_until(c, """
    (() => {
      const dlg = [...document.querySelectorAll('.el-dialog__body')]
        .find(d => (d.innerText || '').includes('事件明细'));
      if (!dlg) return false;
      return dlg.querySelectorAll('.event-member-table .el-table__body tr').length > 0;
    })()
    """, timeout=30)
    check(ok, '事件详情弹窗打开且明细表有数据行')

    if ok:
        m = ev(c, """
        (() => {
          const dlg = [...document.querySelectorAll('.el-dialog__body')]
            .find(d => (d.innerText || '').includes('事件明细'));
          const nums = [...dlg.querySelectorAll('.summary-cell')].map(x => ({
            n: (x.querySelector('.summary-num') || {}).innerText || '',
            l: (x.querySelector('.summary-label') || {}).innerText || '',
          })).filter(x => x.l);
          return {
            nums,
            rows: dlg.querySelectorAll('.event-member-table .el-table__body tr').length,
            tags: [...dlg.querySelectorAll('.evidence-title .el-tag')].map(e => e.innerText.trim()),
            sumDiff: !!dlg.querySelector('.sum-diff'),
            rowOccur: window.__rowOccur,
            memTotal: (() => {
              const t = [...dlg.querySelectorAll('.evidence-title .el-tag')]
                .map(e => e.innerText.trim()).find(x => /共\\s*\\d+\\s*条/.test(x));
              const mm = t && t.match(/(\\d+)/);
              return mm ? parseInt(mm[1], 10) : null;
            })(),
            fits: (() => {
              const d = dlg.closest('.el-dialog');
              if (!d) return null;
              const r = d.getBoundingClientRect();
              return r.bottom <= window.innerHeight + 1;
            })(),
          };
        })()
        """)
        print('  详情度量: %s' % json.dumps(m, ensure_ascii=False)[:400])
        labels = [x['l'] for x in (m.get('nums') or [])]
        for need in ('累计发生', '待处理', '活跃天数', '最高级别', '首次出现', '最近出现'):
            check(need in labels, '汇总条含「%s」' % need, str(labels))
        check((m.get('rows') or 0) > 0, '明细表格渲染出数据行', 'rows=%s' % m.get('rows'))
        check(any('共' in t for t in (m.get('tags') or [])), '明细区显示总条数徽标',
              str(m.get('tags')))
        check(m.get('sumDiff') is False, '条数与汇总一致，无不一致警告', str(m.get('sumDiff')))
        check(m.get('fits') is not False, '弹窗未超出视口', 'fits=%s' % m.get('fits'))

        # 跨层一致性：列表行的「出现次数」必须等于弹窗汇总的「累计发生」，
        # 也要等于明细区的「共 N 条」。这三处任一不等，用户就会看到自相矛盾的数字。
        occ_val = None
        for x in (m.get('nums') or []):
            if x['l'] == '累计发生':
                occ_val = x['n'].strip()
        row_occ = (m.get('rowOccur') or '').strip()
        check(occ_val is not None and occ_val == row_occ,
              '弹窗「累计发生」== 列表「出现次数」',
              '弹窗=%s 列表=%s' % (occ_val, row_occ))
        check(m.get('memTotal') is not None and str(m.get('memTotal')) == row_occ,
              '明细「共 N 条」== 列表「出现次数」',
              '明细=%s 列表=%s' % (m.get('memTotal'), row_occ))

    print()
    print('=' * 72)
    print('4. 其他关键页面可访问')
    print('=' * 72)
    for path, name in [('/insight', '研判队列'), ('/dashboard', '总览'),
                       ('/assets', '资产'), ('/users', '用户管理')]:
        ev(c, """
        (() => {
          const app = document.querySelector('#app');
          const r = app && app.__vue_app__ && app.__vue_app__.config.globalProperties.$router;
          if (r) r.push('%s').catch(() => {});
        })()
        """ % path)
        # 等到路径真的落到目标页——只看"有没有 #app 元素"会把
        # 空白壳子也算通过，等于没测。
        landed = wait_until(c, "location.pathname === '%s'" % path, timeout=15)
        # 再等主内容区出现实际文本（异步接口回来之前是骨架/空）
        wait_until(c, """
        (() => {
          const m = document.querySelector('.main-content, .app-main, .page-container, main');
          return !!m && (m.innerText || '').trim().length > 20;
        })()
        """, timeout=20)
        info = ev(c, """
        (() => {
          const m = document.querySelector('.main-content, .app-main, .page-container, main')
                    || document.querySelector('#app');
          const txt = (m ? m.innerText : '').replace(/\\s+/g, ' ').trim();
          // 只认真正的错误文案，不拿孤立的 "500" 做匹配——
          // 正文里的计数、时间戳都可能含 500，会把正常页面判成故障。
          const errRe = /出错了|加载失败|页面不存在|网络异常|请求失败|无权限访问|404 Not Found|Internal Server Error/;
          return { path: location.pathname, len: txt.length,
                   head: txt.slice(0, 80), err: errRe.test(document.body.innerText || '') };
        })()
        """)
        ok = bool(landed and info and (info.get('len') or 0) > 20 and not info.get('err'))
        check(ok, '%s 页面渲染正常' % name, json.dumps(info, ensure_ascii=False)[:200])

    print()
    print('=' * 72)
    print('通过 %d 项，失败 %d 项' % (PASS, FAIL))
    for f in FAILURES:
        print('  - ' + f)
    print('=' * 72)
    c.close()
    return 0 if FAIL == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
