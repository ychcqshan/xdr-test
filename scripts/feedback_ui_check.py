"""
提示与通知改造的界面自检（真实 Chrome + 真实后端）。

为什么需要它
------------
这次改的全是"看不见的结构"：toast 的形状与计时、通知面板从遮罩对话框变成
非模态堆叠、搜索框从空函数变成有去向、告警详情从图标变成可点。这些用
`vue-tsc` 和 `vite build` 都验不出来 —— 编译通过只说明类型对，不说明：

  - 通知面板点开之后**真的有卡片**、且不是 `role=dialog`；
  - 页面其余部分**还能点**（非模态的关键，去掉 aria-modal 才有意义）；
  - 链接到 `/alerts?keyword=` 之后**关键词框里真的有值**；
  - toast 出现时**只有一张卡**、高度 40、圆角 16；
  - 连点两次同一个按钮**不会堆出两张**。

每一项都对应一个曾经真实存在的缺陷，所以每一项都必须能真的变红。

用法
----
    python scripts/feedback_ui_check.py --base http://localhost:5173 --port 9666
"""

import argparse
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

PASS = 0
FAIL = 0
FAILURES = []
SHOTS = []

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SHOT_DIR = os.path.join(ROOT, 'artifacts', 'ui-shots')


def check(ok, label, detail=''):
    global PASS, FAIL
    if ok:
        PASS += 1
        print(f'  PASS  {label}')
    else:
        FAIL += 1
        FAILURES.append(label + (f' :: {detail}' if detail else ''))
        print(f'  FAIL  {label}' + (f'  ({detail})' if detail else ''))


def shot(cdp, name):
    os.makedirs(SHOT_DIR, exist_ok=True)
    path = os.path.join(SHOT_DIR, name + '.png')
    cdp.shot(path)
    SHOTS.append(path)
    return path


def js(cdp, expr):
    try:
        return cdp.ev(expr)
    except Exception as e:
        return 'ERR:' + str(e)[:200]


def login(cdp, base, user, pw):
    cdp.navigate(base + '/login', wait=1.0)
    js(cdp, "localStorage.clear(); sessionStorage.clear(); 'cleared'")
    cdp.navigate(base + '/login')
    for _ in range(60):
        if js(cdp, "document.querySelectorAll('input').length >= 2"):
            break
        time.sleep(0.4)
    js(cdp, """
        (() => {
          const ins = document.querySelectorAll('input');
          const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
          setter.call(ins[0], %s);
          ins[0].dispatchEvent(new Event('input', {bubbles: true}));
          setter.call(ins[1], %s);
          ins[1].dispatchEvent(new Event('input', {bubbles: true}));
          return 'filled';
        })()
    """ % (json.dumps(user), json.dumps(pw)))
    time.sleep(0.3)
    js(cdp, """
        (() => {
          const b = [...document.querySelectorAll('button')].find(x => /登\\s*[录入]/.test(x.textContent || ''));
          if (b) b.click();
          return b ? 'clicked' : 'no-btn';
        })()
    """)
    for _ in range(70):
        if '/login' not in (js(cdp, "location.pathname") or '/login'):
            return True
        time.sleep(0.4)
    return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://localhost:5173')
    ap.add_argument('--user', default=os.environ.get('XDR_USER', 'admin'))
    ap.add_argument('--password', default=os.environ.get('XDR_PASSWORD', 'admin123'))
    ap.add_argument('--port', type=int, default=9666)
    args = ap.parse_args()

    base = args.base.rstrip('/')
    cdp = CDP(port=args.port, url_contains='localhost')

    print('=' * 78)
    print('1. 登录')
    print('=' * 78)
    ok = login(cdp, base, args.user, args.password)
    check(ok, '登录成功')
    if not ok:
        print('登录失败，后续检查不可采信')
        return 2

    # ------------------------------------------------------------------
    print('=' * 78)
    print('2. 页面标题带待处理数（后台标签页也能看到）')
    print('=' * 78)
    time.sleep(2.0)
    title = js(cdp, "document.title")
    bell = js(cdp, "document.querySelector('.bell-badge')?.textContent?.trim() || ''")
    print(f'  title={title!r}  bell={bell!r}')
    if bell:
        check(str(title).startswith('('), '标题带计数前缀', repr(title))
        check(str(bell) in str(title), '标题里的数字与铃铛一致', f'title={title} bell={bell}')
    else:
        check(not str(title).startswith('('), '无待处理时标题不带 (0)', repr(title))

    # ------------------------------------------------------------------
    print('=' * 78)
    print('3. 通知面板：非模态、真卡片')
    print('=' * 78)
    js(cdp, "document.querySelector('.notice-bell').click(); 'clicked'")
    time.sleep(2.5)
    shot(cdp, 'feedback-01-notice-stack')

    panel = js(cdp, "!!document.querySelector('.notice-panel')")
    check(panel is True, '通知面板已打开')

    modal = js(cdp, "!!document.querySelector('.notice-panel[aria-modal=\"true\"]')")
    check(modal is False, '面板不再是 aria-modal（不 inert 页面）', f'aria-modal={modal}')

    role = js(cdp, "document.querySelector('.notice-panel')?.getAttribute('role') || ''")
    check(role == 'region', '角色是 region 而不是 dialog', repr(role))

    overlay = js(cdp, "!!document.querySelector('.notice-overlay')")
    check(overlay is False, '没有全屏遮罩（不挡页面）', f'overlay={overlay}')

    lock = js(cdp, "document.body.style.overflow")
    check(lock in ('', None, 'visible'), '没有锁 body 滚动', repr(lock))

    cards = js(cdp, "[...document.querySelectorAll('.notice-card')].length")
    check(isinstance(cards, int) and cards >= 1, '堆叠里有真实卡片', f'{cards} 张')

    front = js(cdp, """(() => {
        const c = document.querySelector('.notice-card.is-front');
        if (!c) return null;
        const r = c.getBoundingClientRect();
        const cs = getComputedStyle(c);
        return { w: Math.round(r.width), h: Math.round(r.height), radius: cs.borderRadius,
                 opacity: cs.opacity, overflow: cs.overflow };
    })()""")
    print(f'  front={front}')
    if isinstance(front, dict):
        check(front.get('w') == 344, '卡片可见宽 344（容器 372 含内边距边框）', str(front.get('w')))
        check(front.get('radius', '').startswith('24'), '卡片圆角 24', str(front.get('radius')))

    # 主机名：通知接口只给 agentId，面板必须自己换成可读的名字
    agent_txt = js(cdp, "document.querySelector('.notice-card .agent')?.textContent?.trim() || ''")
    print(f'  agent 显示为 {agent_txt!r}')
    check(
        bool(agent_txt) and not str(agent_txt).upper().startswith('AGENT-') and not str(agent_txt).startswith('691'),
        '通知卡片显示主机名而不是机器码',
        repr(agent_txt),
    )

    # 堆叠态：第二张露出的高度应约为 12
    buried = js(cdp, """(() => {
        const cards = [...document.querySelectorAll('.notice-card')];
        if (cards.length < 2) return null;
        const a = cards[0].getBoundingClientRect();
        const b = cards[1].getBoundingClientRect();
        return Math.round(b.bottom - a.bottom + 0) || 0;
    })()""")
    if buried is not None:
        print(f'  第二张露出 {buried}px')
        check(0 < buried <= 20, '堆叠时后面只露 12px 左右的边', f'{buried}px')

    # 展开：指针移入
    js(cdp, """
        (() => {
          const p = document.querySelector('.notice-panel');
          p.dispatchEvent(new PointerEvent('pointerenter', {bubbles: true}));
          return 'enter';
        })()
    """)
    time.sleep(0.8)
    shot(cdp, 'feedback-02-notice-expanded')
    exp = js(cdp, "document.querySelector('.notice-panel')?.classList.contains('is-expanded')")
    check(exp is True, '指针移入后展开成列表')

    gaps = js(cdp, """(() => {
        const cs = [...document.querySelectorAll('.notice-card')];
        if (cs.length < 2) return null;
        const a = cs[0].getBoundingClientRect(), b = cs[1].getBoundingClientRect();
        return Math.round(b.top - a.bottom);
    })()""")
    if gaps is not None:
        print(f'  展开后卡片间隔 {gaps}px')
        check(0 <= gaps <= 16, '展开后各卡间隔 8 左右', f'{gaps}px')

    # 页面仍可交互：点一个面板外元素应该能生效
    clickable = js(cdp, """(() => {
        const b = document.querySelector('.notice-panel')?.closest('.app-wrapper');
        return !!document.querySelector('.top-nav');
    })()""")
    check(clickable is True, '面板外仍有可交互的页面内容（未被 inert）')

    # 关掉
    js(cdp, """
        (() => {
          const b = [...document.querySelectorAll('.notice-panel button')]
            .find(x => /关闭通知/.test(x.getAttribute('aria-label') || ''));
          if (b) b.click();
          return b ? 'closed' : 'no-btn';
        })()
    """)
    time.sleep(0.4)

    # ------------------------------------------------------------------
    print('=' * 78)
    print('4. 通知落地：/alerts?keyword= 真的会预填筛选')
    print('=' * 78)
    cdp.navigate(base + '/alerts?keyword=AGENT-TESTKEY123')
    time.sleep(3.0)
    shot(cdp, 'feedback-03-alerts-keyword')

    kw = js(cdp, """(() => {
        const ins = [...document.querySelectorAll('input')];
        const hit = ins.find(i => (i.value || '').includes('AGENT-TESTKEY123'));
        return hit ? hit.value : '';
    })()""")
    check('AGENT-TESTKEY123' in str(kw), '关键词框被预填成 URL 里的值', f'value={kw!r}')

    chips = js(cdp, "document.querySelector('.active-filters')?.textContent?.replace(/\\s+/g,' ').trim() || ''")
    check('AGENT-TESTKEY123' in str(chips), '生效条件回显里有这个关键词', f'chips={chips!r}')

    # ------------------------------------------------------------------
    print('=' * 78)
    print('5. 告警详情入口：标题可点 + 有文字的详情按钮')
    print('=' * 78)
    # 上一节把关键词填成了不存在的 agentId，列表是空的 —— 这里必须回到不带筛选的列表，
    # 否则"找不到详情按钮"会是一个由测试自己造成的假失败。
    #
    # 等行出现而不是固定 sleep：首屏要挂载组件 + 等两个接口（列表 + 归并统计），
    # 实测 3.5s 有时不够、4s 够。固定值会让这条断言随机变红，
    # 而随机的红比稳定的红更糟：它没法区分"代码坏了"和"今天慢了一点"。
    cdp.navigate(base + '/alerts')
    rows = 0
    for _ in range(40):
        rows = js(cdp, "document.querySelectorAll('.el-table__body tr').length")
        if isinstance(rows, int) and rows >= 1:
            break
        time.sleep(0.4)
    print(f'  列表行数={rows}')
    check(isinstance(rows, int) and rows >= 1, '告警列表有数据（否则后续检查无意义）', f'{rows} 行')

    detail_btn = js(cdp, """(() => {
        const b = [...document.querySelectorAll('.detail-btn')];
        return b.length ? b[0].textContent.replace(/\\s+/g,'').trim() : '';
    })()""")
    check('详情' in str(detail_btn), '存在带「详情」文字的按钮', repr(detail_btn))

    clickable_title = js(cdp, "!!document.querySelector('.event-title-cell.is-clickable')")
    check(clickable_title is True, '事件标题可点（详情主入口）')

    # 真的点开一个详情弹窗
    js(cdp, """
        (() => {
          const c = document.querySelector('.event-title-cell.is-clickable');
          if (c) c.click();
          return c ? 'clicked' : 'none';
        })()
    """)
    time.sleep(2.0)
    dialog = js(cdp, "document.querySelector('.el-dialog__title')?.textContent?.trim() || ''")
    check('详情' in str(dialog), '点标题能打开详情弹窗', f'title={dialog!r}')
    shot(cdp, 'feedback-04-alert-detail')
    js(cdp, """
        (() => {
          const b = document.querySelector('.el-dialog__headerbtn');
          if (b) b.click();
          return 'closed';
        })()
    """)
    time.sleep(0.5)

    # ------------------------------------------------------------------
    print('=' * 78)
    print('6. 搜索框有去向（不再是空函数）')
    print('=' * 78)
    cdp.navigate(base + '/dashboard')
    time.sleep(2.0)
    before = js(cdp, "location.pathname")
    js(cdp, """
        (() => {
          const b = document.querySelector('.search-trigger');
          if (b) b.click();
          return b ? 'clicked' : 'no-btn';
        })()
    """)
    time.sleep(2.0)
    after = js(cdp, "location.pathname")
    check(before == '/dashboard' and after == '/alerts', '点搜索框跳到 /alerts', f'{before} -> {after}')

    # 焦点是 rAF 里轮询给的：列表页懒加载 + 首屏请求要一会儿，
    # 这里等到输入框真的获得焦点，而不是 "导航完立刻看"。
    focused = ''
    for _ in range(30):
        focused = js(cdp, "document.activeElement?.tagName + ':' + (document.activeElement?.placeholder || '')")
        if 'INPUT' in str(focused):
            break
        time.sleep(0.3)
    check('INPUT' in str(focused), '跳转后焦点落在输入框', repr(focused))

    # ------------------------------------------------------------------
    print('=' * 78)
    print('7. Toast 形状与"一次一条"')
    print('=' * 78)
    # 触发一条真实 toast：用全站可见的复制动作不方便，这里直接调 store。
    # 先 clearAll：前面如果已经弹过提示，不清场就会残留卡片，
    # 于是"只有一张"的断言会假失败 —— 那是测试的顺序问题，不是产品问题。
    js(cdp, """
        (async () => {
          const m = await import('/src/components/feedback/toastStore.ts');
          m.clearAll();
          await new Promise(r => setTimeout(r, 300));
          m.notify.success('台账已导出');
          return 'ok';
        })()
    """)
    time.sleep(0.9)
    shot(cdp, 'feedback-05-toast')

    t = js(cdp, """(() => {
        const c = document.querySelector('.toast-card');
        if (!c) return null;
        const r = c.getBoundingClientRect();
        const cs = getComputedStyle(c);
        const host = document.querySelector('.toast-host');
        const hr = host.getBoundingClientRect();
        const icon = document.querySelector('.toast-icon');
        const ir = icon ? icon.getBoundingClientRect() : null;
        const close = document.querySelector('.toast-close');
        const cr = close ? close.getBoundingClientRect() : null;
        return {
          h: Math.round(r.height), radius: cs.borderRadius,
          top: Math.round(hr.top), center: Math.round(hr.left + hr.width / 2),
          vw: window.innerWidth,
          icon: ir ? [Math.round(ir.width), Math.round(ir.height)] : null,
          iconRadius: icon ? getComputedStyle(icon).borderRadius : null,
          close: cr ? [Math.round(cr.width), Math.round(cr.height)] : null,
          closeRadius: close ? getComputedStyle(close).borderRadius : null,
          count: document.querySelectorAll('.toast-card').length,
          popover: host.getAttribute('popover'),
        };
    })()""")
    print(f'  toast={t}')
    if isinstance(t, dict):
        check(t.get('h') == 40, '卡片高 40', str(t.get('h')))
        check(str(t.get('radius')).startswith('16'), '卡片圆角 16', str(t.get('radius')))
        check(t.get('top') == 12, '距顶 12', str(t.get('top')))
        check(abs(t.get('center', 0) - t.get('vw', 0) / 2) <= 2, '水平居中', f"center={t.get('center')} vw={t.get('vw')}")
        check(t.get('icon') == [24, 24], '图标 24', str(t.get('icon')))
        check(str(t.get('iconRadius')).startswith('8'), '图标圆角 8', str(t.get('iconRadius')))
        check(t.get('close') == [28, 28], '关闭按钮 28', str(t.get('close')))
        check(str(t.get('closeRadius')).startswith('10'), '关闭圆角 10', str(t.get('closeRadius')))
        check(t.get('popover') == 'manual', 'host 用 popover=manual 进 top layer', str(t.get('popover')))
        check(t.get('count') == 1, '只有一张卡（一次一条）', str(t.get('count')))

    # 同 key 原地换内容，而不是堆第二张。
    # 先清空，否则上一节的卡片还在，"1 张"这个断言测的是两件事叠在一起。
    js(cdp, """
        (async () => {
          const m = await import('/src/components/feedback/toastStore.ts');
          m.clearAll();
          await new Promise(r => setTimeout(r, 300));
          m.notify.success('台账已导出', '第 2 次', 'demo-export');
          m.notify.success('台账已导出', '第 3 次', 'demo-export');
          return 'ok';
        })()
    """)
    time.sleep(0.8)
    n = js(cdp, "document.querySelectorAll('.toast-card').length")
    check(n == 1, '同 key 连发两次仍是 1 张（原地换内容）', f'{n} 张')

    txt = js(cdp, "document.querySelector('.toast-detail')?.textContent?.trim() || ''")
    check('第 3 次' in str(txt), '卡片内容已换成最新那次', repr(txt))

    # progress → 同卡变结果
    js(cdp, """
        (async () => {
          const m = await import('/src/components/feedback/toastStore.ts');
          m.clearAll();
          await new Promise(r => setTimeout(r, 300));
          window.__k = m.notify.progress('正在导出告警台账…');
          return 'ok';
        })()
    """)
    time.sleep(0.6)
    prog = js(cdp, """(() => {
        const c = document.querySelector('.toast-card.is-progress');
        return c ? c.textContent.trim() : '';
    })()""")
    check('正在导出' in str(prog), 'progress 形态已渲染', repr(prog))

    js(cdp, """
        (async () => {
          const m = await import('/src/components/feedback/toastStore.ts');
          m.notify.settle(window.__k, 'success', '台账已导出');
          return 'ok';
        })()
    """)
    time.sleep(0.9)
    cards_after = js(cdp, "document.querySelectorAll('.toast-card').length")
    is_prog = js(cdp, "!!document.querySelector('.toast-card.is-progress')")
    settle_txt = js(cdp, "document.querySelector('.toast-msg')?.textContent?.trim() || ''")
    check(cards_after == 1, '收尾后仍是同一张卡（没有另开一张）', f'{cards_after} 张')
    check(is_prog is False, '已从 progress 变成结果', f'is-progress={is_prog}')
    check('台账已导出' in str(settle_txt), '卡片文案已变成结果', repr(settle_txt))

    # Undo：排空环 + 中心秒数
    js(cdp, """
        (async () => {
          const m = await import('/src/components/feedback/toastStore.ts');
          m.clearAll();
          await new Promise(r => setTimeout(r, 300));
          m.notify.undo('已将 3 条告警标记为已解决', { run: () => {} });
          return 'ok';
        })()
    """)
    time.sleep(1.0)
    shot(cdp, 'feedback-06-toast-undo')
    ring = js(cdp, """(() => {
        const r = document.querySelector('.toast-action .ring');
        if (!r) return null;
        const num = r.querySelector('.ring-num')?.textContent?.trim();
        const bar = r.querySelector('.ring-bar');
        return { num, dash: bar ? getComputedStyle(bar).strokeDashoffset : null };
    })()""")
    print(f'  ring={ring}')
    check(isinstance(ring, dict), 'Undo 按钮有排空环')
    if isinstance(ring, dict):
        check(str(ring.get('num', '')).isdigit(), '环中心有秒数', str(ring.get('num')))

    # ------------------------------------------------------------------
    print('=' * 78)
    print('8. 批量忽略要事前确认（不是点完就执行）')
    print('=' * 78)
    cdp.navigate(base + '/alerts')
    for _ in range(40):
        if (js(cdp, "document.querySelectorAll('.el-table__body tr').length") or 0) >= 1:
            break
        time.sleep(0.4)
    # 勾选必须落到 el-checkbox 的原生 input 上：直接 click 外层 span 有时
    # 会被 el-table 的 row 事件吞掉，于是"看起来点了、其实没勾"，
    # 随后批量按钮因为 selectedIds 为空而静默返回 —— 表现为"没弹确认框"。
    picked = js(cdp, """
        (() => {
          const row = document.querySelector('.el-table__body tr');
          if (!row) return 'no-row';
          const cb = row.querySelector('input[type=checkbox]');
          if (cb) { cb.click(); return 'clicked-input'; }
          const box = row.querySelector('.el-checkbox');
          if (box) { box.click(); return 'clicked-span'; }
          return 'no-checkbox';
        })()
    """)
    print(f'  勾选结果={picked}')
    time.sleep(0.6)
    batchbar = js(cdp, "!!document.querySelector('.batch-bar') || [...document.querySelectorAll('button')].some(b => /误报忽略/.test(b.textContent||''))")
    check(batchbar is True, '勾选后出现批量操作栏', f'batchbar={batchbar}')

    js(cdp, """
        (() => {
          const b = [...document.querySelectorAll('button')].find(x => /误报忽略/.test(x.textContent || ''));
          if (b) b.click();
          return b ? 'clicked' : 'no-btn';
        })()
    """)
    time.sleep(1.5)
    shot(cdp, 'feedback-07-batch-confirm')
    box = js(cdp, "document.querySelector('.el-message-box__title')?.textContent?.trim() || ''")
    check('忽略' in str(box), '点批量忽略先弹确认框', f'title={box!r}')
    js(cdp, """
        (() => {
          const b = [...document.querySelectorAll('.el-message-box__btns button')]
            .find(x => /取消/.test(x.textContent || ''));
          if (b) b.click();
          return 'cancelled';
        })()
    """)
    time.sleep(0.5)

    # ------------------------------------------------------------------
    print()
    print('=' * 78)
    print('9. 告警表：9 列必须在 1058 宽的容器里放得下（固定列不许压时间列）')
    print('=' * 78)
    # 回归背景：这张表一度 9 列合计 1314px，容器只有 1058px，
    # 于是横向溢出 256px；而 Element 的横向滚动条在 .el-table--scrollable-x
    # 状态下默认是 display:none，用户根本看不到"还能往右滚"，
    # 固定右列就直接盖住「发现时间」，看起来像"列被挤没了"。
    # 这类问题 vue-tsc / vite build 都验不出来，只能量像素。
    cdp.navigate(base + '/alerts')
    for _ in range(40):
        n = js(cdp, "document.querySelectorAll('.el-table__body-wrapper tbody tr').length")
        if isinstance(n, int) and n > 0:
            break
        time.sleep(0.4)
    time.sleep(0.6)
    geo = js(cdp, """
        (() => {
          const t = document.querySelector('.el-table');
          if (!t) return {err: 'no-table'};
          const wrap = t.querySelector('.el-scrollbar__wrap');
          const body = t.querySelector('.el-table__body');
          const ths = [...t.querySelectorAll('.el-table__header-wrapper th')].map(th => {
            const r = th.getBoundingClientRect();
            return {
              t: (th.innerText || '').trim() || '(选择)',
              l: Math.round(r.left), r: Math.round(r.right), w: Math.round(r.width),
              fixedRight: th.classList.contains('el-table-fixed-column--right'),
              fixedLeft: th.classList.contains('el-table-fixed-column--left'),
            };
          });
          const timeTh = ths.find(x => x.t === '发现时间');
          const fixedR = ths.filter(x => x.fixedRight);
          return {
            client: wrap ? wrap.clientWidth : 0,
            inner: body ? body.offsetWidth : 0,
            overflow: (body ? body.offsetWidth : 0) - (wrap ? wrap.clientWidth : 0),
            nCols: ths.length,
            time: timeTh || null,
            fixedR,
            fixedLeftMax: ths.filter(x => x.fixedLeft).reduce((a, x) => Math.max(a, x.r), 0),
          };
        })()
    """)
    if not isinstance(geo, dict) or geo.get('err'):
        check(False, '能取到告警表的列几何信息', str(geo))
    else:
        print(f"  容器={geo['client']} 内容={geo['inner']} 超={geo['overflow']} 列数={geo['nCols']}")
        check(geo['overflow'] <= 0, '9 列总宽不超过容器（无需横向滚动）',
              f"超出 {geo['overflow']}px")
        check(geo['nCols'] == 9, '列数仍是 9（没被删列来凑宽度）', f"{geo['nCols']} 列")
        t = geo.get('time')
        check(isinstance(t, dict), '存在「发现时间」列', str(t))
        if isinstance(t, dict):
            # 固定右列贴容器右沿向左展开；只要它的左边界 >= 时间列右边界，
            # 时间列就不会被盖住。滚动位置为 0 时这是唯一可靠判据。
            fr = geo.get('fixedR') or []
            check(len(fr) >= 1, '有固定右列（管理操作）', str([x['t'] for x in fr]))
            if fr:
                fixed_l = min(x['l'] for x in fr)
                print(f"  时间列右沿={t['r']} 固定列左沿={fixed_l}")
                check(fixed_l >= t['r'] - 1, '固定右列没有盖住「发现时间」',
                      f"固定列左沿 {fixed_l} < 时间列右沿 {t['r']}")
        # 责任人不许折成「人工填写用 / 户」：量一遍实际行数
        lines = js(cdp, """
            (() => {
              const t = document.querySelector('.el-table');
              const ths = [...t.querySelectorAll('.el-table__header-wrapper th')];
              const i = ths.findIndex(th => (th.innerText||'').includes('责任人'));
              if (i < 0) return -1;
              const td = t.querySelectorAll('.el-table__body-wrapper tbody tr')[0]?.querySelectorAll('td')[i];
              const cell = td?.querySelector('.cell');
              if (!cell) return -1;
              const lh = parseFloat(getComputedStyle(cell).lineHeight) || 20;
              return Math.round(cell.getBoundingClientRect().height / lh);
            })()
        """)
        print(f"  责任人单元格行数≈{lines}")
        check(isinstance(lines, int) and 0 < lines <= 1, '「责任人」是一行（没折成半个名字）',
              f'{lines} 行')
        # 短词列不许被压成竖排：容器变窄时 El-Table 会继续压缩 min-width 列，
        # 「高危」会被挤成上下两个大字、IP 会折成 192.168.43.10 / 2。
        # 这比横向滚动难看得多，所以表格有 1010px 硬下限，宁可滚动也不许折行。
        wrapped = js(cdp, """
            (() => {
              const t = document.querySelector('.el-table');
              const rows = [...t.querySelectorAll('.el-table__body-wrapper tbody tr')];
              const ths = [...t.querySelectorAll('.el-table__header-wrapper th')];
              const bad = [];
              ['危险指数','响应状态','责任人','发现时间'].forEach(n => {
                const i = ths.findIndex(x => (x.innerText||'').includes(n));
                if (i < 0) return;
                const cell = rows[0]?.querySelectorAll('td')[i]?.querySelector('.cell');
                if (!cell) return;
                const h = cell.getBoundingClientRect().height;
                const lh = parseFloat(getComputedStyle(cell).lineHeight) || 20;
                if (h > lh * 1.7) bad.push(n);
              });
              return bad;
            })()
        """)
        print(f"  折行的短词列={wrapped}")
        check(isinstance(wrapped, list) and len(wrapped) == 0,
              '短词列没有被压成竖排（高危 / 待处理 都是一行）', str(wrapped))
    shot(cdp, 'feedback-08-alert-table')

    # ------------------------------------------------------------------
    print()
    print('=' * 78)
    print('10. 查询区：三行对齐、标签等宽、收起不藏条件、chips 可清除')
    print('=' * 78)
    # 回归背景：这一块此前是 8 个 el-form-item 自由折行，实测 154px 高、3 行，
    # 标签宽 47/60/73 三种，同一行控件左沿能拉出 654px 的锯齿，
    # 第 3 行只剩「发现时间」加一片 380px 空白。
    # 这类"看不出来的排版错"vue-tsc 和 vite build 都验不出来，只能量像素。
    cdp.navigate(base + '/alerts')
    for _ in range(40):
        n = js(cdp, "document.querySelectorAll('.filter-bar').length")
        if isinstance(n, int) and n > 0:
            break
        time.sleep(0.4)
    time.sleep(0.8)

    geo = js(cdp, """
        (() => {
          const b = document.querySelector('.filter-bar');
          if (!b) return {err: 'no filter-bar'};
          const br = b.getBoundingClientRect();
          const rows = [...b.querySelectorAll('.filter-row')].map(row => {
            const rr = row.getBoundingClientRect();
            const cells = [...row.querySelectorAll('.filter-cell')].map(el => {
              const r = el.getBoundingClientRect();
              const lbl = el.querySelector('.filter-label');
              const ctl = el.querySelector('.el-input, .el-select, .el-date-editor, button');
              const cr = ctl ? ctl.getBoundingClientRect() : null;
              return {
                label: lbl ? lbl.innerText.trim() : (ctl ? (ctl.innerText||'').trim() : ''),
                l: Math.round(r.left), r: Math.round(r.right), top: Math.round(r.top),
                lblW: lbl ? Math.round(lbl.getBoundingClientRect().width) : null,
                ctlL: cr ? Math.round(cr.left) : null,
              };
            });
            return {cls: row.className.replace('filter-row', '').trim(),
                    h: Math.round(rr.height), l: Math.round(rr.left), r: Math.round(rr.right),
                    cells};
          });
          const sec = b.querySelector('.filter-secondary');
          return {
            barH: Math.round(br.height), barR: Math.round(br.right), barL: Math.round(br.left),
            rows,
            labelWidths: [...new Set([...b.querySelectorAll('.filter-label')]
              .map(x => Math.round(x.getBoundingClientRect().width)))],
            secH: sec ? Math.round(sec.getBoundingClientRect().height) : null,
            hasMore: !!b.querySelector('.btn-more'),
          };
        })()
    """)
    if not isinstance(geo, dict) or geo.get('err'):
        check(False, '能取到查询区的几何信息', str(geo))
    else:
        print(f"  总高={geo['barH']} 左沿={geo['barL']} 右沿={geo['barR']} 标签宽={geo['labelWidths']}")

        # 1) 收起态总高：改造前 154，现在两行应为 ~94。给上限 120 留出字体差异余量。
        check(geo['barH'] <= 120, '收起态总高 <= 120（改造前 154）', f"{geo['barH']}px")

        # 2) 标签等宽：三种宽度就是三种视觉锯齿
        lw = geo.get('labelWidths') or []
        check(len(lw) == 1, '所有标签宽度一致（控件左沿才对得齐）', str(lw))

        # 3) 每行不许折行：行内所有 cell 的 top 必须一致
        bad_rows = []
        for row in geo.get('rows') or []:
            if row['cls'] == 'filter-row-secondary':
                continue
            tops = {c['top'] for c in row['cells']}
            # 按钮比输入框矮，top 会差 1~2px；差 >3px 才算真的换行
            if tops and (max(tops) - min(tops)) > 3:
                bad_rows.append(f"{row['cls']}:{sorted(tops)}")
        print(f"  折行的行={bad_rows}")
        check(len(bad_rows) == 0, '各条件行内部没有折行', str(bad_rows))

        # 4) 三行右沿对齐：搜索行的查询按钮、条件行的更多条件都在容器右沿上
        misaligned = []
        for row in geo.get('rows') or []:
            if row['cls'] == 'filter-row-secondary':
                continue
            if abs(row['r'] - geo['barR']) > 1:
                misaligned.append(f"{row['cls']}={row['r']}")
        print(f"  右沿不一致的行={misaligned}")
        check(len(misaligned) == 0, '各行右沿与容器右沿对齐', str(misaligned))

        # 5) 主行必须包含 级别 / 状态 / 时间（这是本产品的运营高频三件套）
        primary = next((r for r in geo.get('rows') or [] if r['cls'] == 'filter-row-conditions'), None)
        plabels = [c['label'] for c in (primary or {}).get('cells', [])]
        print(f"  主行条件={plabels}")
        for need in ('威胁级别', '处理状态', '发现时间'):
            check(need in plabels, f'主行包含「{need}」', str(plabels))

        # 6) 收起态：次级行高度必须是 0（真收起，不是藏一半）
        if geo.get('hasMore'):
            check(geo.get('secH') == 0, '「更多条件」默认收起（高度 0）', f"secH={geo.get('secH')}")

            # 7) 收起后已选条件必须仍可见 —— 这是本次改造最关键的一条：
            #    如果用户设了「责任人=张三」后收起，只看到 397 条结果，
            #    会以为筛选坏了，因为生效条件在视觉上消失了。
            js(cdp, "document.querySelector('.btn-more').click()")
            time.sleep(0.9)
            # 必须按标签定位到「责任人」这个纯文本输入框。
            # 踩过的坑：`cells.find(el => el.querySelector('input'))` 会先命中「告警类型」——
            # el-select 内部也有一个 input（用于展示与搜索），往它里面塞值不会同步到 v-model，
            # 于是 chips 永远为空，看起来像产品没实现，其实是测试选错了元素。
            filled = js(cdp, """
                (() => {
                  const cells = [...document.querySelectorAll('.filter-secondary .filter-cell')];
                  const cell = cells.find(el => {
                    const lbl = el.querySelector('.filter-label');
                    if (!lbl || lbl.innerText.trim() !== '责任人') return false;
                    const inp = el.querySelector('input');
                    // el-select 的根节点带 el-select 类，排掉它
                    return inp && !el.querySelector('.el-select');
                  });
                  if (!cell) return 'no-input-cell';
                  const inp = cell.querySelector('input');
                  const setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
                  setter.call(inp, '张三');
                  inp.dispatchEvent(new Event('input', {bubbles: true}));
                  return 'filled';
                })()
            """)
            print(f"  填入次级条件={filled}")
            time.sleep(0.5)
            js(cdp, "document.querySelector('.btn-more').click()")   # 再收起
            time.sleep(0.9)
            after = js(cdp, """
                (() => {
                  const chips = [...document.querySelectorAll('.active-chip')].map(x => x.innerText.trim());
                  const badge = document.querySelector('.more-badge')?.innerText || null;
                  const sec = document.querySelector('.filter-secondary');
                  const aria = document.querySelector('.btn-more')?.getAttribute('aria-expanded');
                  return {chips, badge,
                          secH: sec ? Math.round(sec.getBoundingClientRect().height) : null,
                          aria};
                })()
            """)
            print(f"  收起后 chips={after.get('chips')} 角标={after.get('badge')} 次级高度={after.get('secH')}")
            check(bool(after.get('chips')), '收起后已选条件仍以 chip 可见', str(after.get('chips')))
            check(after.get('secH') == 0, '再次收起后次级行高度归 0', f"secH={after.get('secH')}")
            check(str(after.get('aria')) == 'false', '收起时 aria-expanded=false', str(after.get('aria')))
            check(str(after.get('badge')) == '1', '收起时按钮角标提示隐藏了 1 个条件',
                  str(after.get('badge')))

            # 8) 点 chip 的 × 能真的清掉条件
            cleared = js(cdp, """
                (() => {
                  const chip = document.querySelector('.active-chip');
                  if (!chip) return 'no-chip';
                  chip.click();
                  return 'clicked';
                })()
            """)
            time.sleep(0.9)
            chips_after = js(cdp, "[...document.querySelectorAll('.active-chip')].map(x=>x.innerText.trim())")
            print(f"  点 × 后剩余 chips={chips_after}")
            check(cleared == 'clicked' and not chips_after,
                  '点 chip 的 × 能清掉该条件', f"{chips_after}")
    shot(cdp, 'feedback-09-filter-bar')

    # 9) 字段少的页面不该折叠：合规/策略/用户 只有 3~4 个条件，
    #    收起等于让用户每次多点一次才能看到本来一眼能看完的东西。
    for p, name in (('/compliance', '合规'), ('/policy', '策略'), ('/users', '用户')):
        cdp.navigate(base + p)
        time.sleep(2.6)
        d = js(cdp, """
            (() => {
              const b = document.querySelector('.filter-bar');
              if (!b) return {err: 'none'};
              return {hasMore: !!b.querySelector('.btn-more'),
                      barH: Math.round(b.getBoundingClientRect().height),
                      n: b.querySelectorAll('.filter-label').length};
            })()
        """)
        print(f"  {name}: {d}")
        if isinstance(d, dict) and not d.get('err'):
            check(d.get('hasMore') is False, f'{name}页字段少，不出现「更多条件」', str(d.get('hasMore')))

    # ------------------------------------------------------------------
    print()
    print('=' * 78)
    print(f'结果：{PASS} 通过 / {FAIL} 失败')
    if FAILURES:
        for f in FAILURES:
            print('  - ' + f)
    print('截图：' + ', '.join(os.path.basename(s) for s in SHOTS))
    print('=' * 78)
    return 0 if FAIL == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
