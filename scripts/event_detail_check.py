"""事件详情自检：确认「归并视图说的次数」与「明细里真的有那么多条」一致。

为什么需要这个脚本
------------------
归并视图（按事件）最容易出的一类假实现是：列表上算了个 COUNT(*)=193，
点详情却只打开组内一条代表告警。用户看到的是"写 193，点开 1 条"，
于是合理怀疑归并是编出来的数字。这类问题用眼睛看不出来——列表本身是对的，
错的是「点进去之后的那一层」，而那一层以前根本不存在。

本脚本断言的是两者的一致性，不是某个具体数字：
  归并行.occurrences  ==  明细接口返回的 total
且明细里每一条的 agentId / threatType / title 都等于归并键
（否则"次数"统计的就不是同一个事件）。

用法
----
    python scripts/event_detail_check.py --base http://127.0.0.1:5173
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
    """
    执行 JS，异常转成 'ERR:' 字符串返回。

    单条断言失败（元素还没渲染、被条件分支跳过）在界面自检里很常见，
    让它中断整个脚本会丢掉"后面本来能过"的结果，反而看不出整体状况。
    """
    try:
        return cdp.ev(expr)
    except Exception as e:
        return 'ERR:' + str(e)[:200]


def wait_for(cdp, expr, timeout=25, interval=0.4):
    end = time.time() + timeout
    while time.time() < end:
        try:
            if js(cdp, expr):
                return True
        except Exception:
            pass
        time.sleep(interval)
    return False


def login(cdp, base, user, pw):
    """真实登录：清空令牌后走登录表单，凭 localStorage 里的令牌判定成功。

    判定依据只能是"拿到令牌"：用"URL 不含 login"判断会恒为真
    （登录前页面就在 /login），登录失败也报成功。
    """
    cdp.navigate(base + '/login', wait=1.0)
    js(cdp, "localStorage.clear(); sessionStorage.clear(); 'cleared'")
    cdp.navigate(base + '/login')
    ok = wait_for(cdp, "document.querySelectorAll('input').length >= 2", timeout=30)
    check(ok, '登录页渲染出输入框')
    if not ok:
        return False

    fill = """
    (() => {
      const setVal = (el, v) => {
        const setter = Object.getOwnPropertyDescriptor(
          window.HTMLInputElement.prototype, 'value').set;
        setter.call(el, v);
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
      };
      const ins = [...document.querySelectorAll('input')];
      if (ins.length < 2) return 'no-inputs';
      setVal(ins[0], %s);
      setVal(ins[1], %s);
      return 'ok';
    })()
    """ % (json.dumps(user), json.dumps(pw))
    check(js(cdp, fill) == 'ok', '填写账号口令')

    click_login = """
    (() => {
      const form = document.querySelector('form');
      const btns = [...(form ? form.querySelectorAll('button')
                            : document.querySelectorAll('button'))];
      // 文案是「安全登入系统」，是"登入"不是"登录"，只匹配 /登录/ 会漏
      const b = btns.find(x => /登[录入]|login|sign\\s*in/i.test(x.innerText || ''));
      if (!b) return 'no-button';
      b.click();
      return 'clicked';
    })()
    """
    check(js(cdp, click_login) == 'clicked', '点击登录按钮')
    ok = wait_for(
        cdp,
        "(localStorage.getItem('accessToken')||localStorage.getItem('token')||'').length > 20",
        timeout=30)
    tok = js(cdp, "localStorage.getItem('accessToken') || localStorage.getItem('token') || ''")
    check(ok and isinstance(tok, str) and len(tok) > 20, '登录成功（拿到令牌）')
    return ok


def fetch_json(cdp, url):
    """在页面内发起请求（自动带鉴权头），把结果取回 Python 侧。

    不直接用 Python 拼 Authorization：那需要把令牌从浏览器里读出来再传，
    而浏览器自己发请求天然复用了登录态，也更接近真实调用路径。
    """
    expr = """
    (async () => {
      const r = await fetch(%s, {
        headers: {
          'Authorization': 'Bearer ' + (localStorage.getItem('accessToken')
            || localStorage.getItem('token') || '')
        }
      });
      const t = await r.text();
      try { return { status: r.status, body: JSON.parse(t) }; }
      catch (e) { return { status: r.status, body: t.slice(0, 300) }; }
    })()
    """ % json.dumps(url)
    return js(cdp, expr)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://localhost:5173')
    ap.add_argument('--user-file', default='')
    # 默认 admin/admin123：本仓各 UI 自检脚本的统一约定。
    # artifacts/creds/admin.txt 里的 e2e_admin2 是往次 E2E 留下的临时账号，
    # 库重置后并不存在 —— 用它只会卡在登录，而失败原因看起来像"界面坏了"。
    ap.add_argument('--user', default=os.environ.get('XDR_USER', 'admin'))
    ap.add_argument('--password', default=os.environ.get('XDR_PASSWORD', 'admin123'))
    ap.add_argument('--port', type=int, default=9555)
    ap.add_argument('--api', default='http://localhost:8000/api/v1')
    args = ap.parse_args()

    base = args.base.rstrip('/')
    if args.user_file:
        if not os.path.exists(args.user_file):
            print('缺少账号文件：' + args.user_file)
            return 2
        with open(args.user_file, encoding='utf-8') as f:
            lines = [x.strip() for x in f.read().splitlines() if x.strip()]
        user, pw = lines[0], lines[1]
    else:
        user, pw = args.user, args.password

    cdp = CDP(port=args.port, url_contains='localhost')
    cdp.send('Emulation.setDeviceMetricsOverride', width=1440, height=900,
             deviceScaleFactor=1, mobile=False)
    # 必须强制聚焦模拟。Chrome 窗口在后台/最小化时 document.visibilityState 是
    # "hidden"，浏览器会把 requestAnimationFrame 完全挂起 —— 而 AppLayout 的路由
    # 切换用了 <transition mode="out-in">，过渡靠 rAF 推进。于是 DOM 已经渲染、
    # 却永远停在 page-fade-enter-from（opacity:0），从外部看就是"页面没渲染"。
    # Page.bringToFront 对最小化的独立窗口无效，只有这个开关能把状态改成 visible。
    cdp.send('Emulation.setFocusEmulationEnabled', enabled=True)

    print('=' * 78)
    print('1. 登录')
    print('=' * 78)
    if not login(cdp, base, user, pw):
        print('登录失败，后续断言无法进行')
        return 1

    print()
    print('=' * 78)
    print('2. 归并视图取一组真实数据')
    print('=' * 78)
    # size 取 100 而不是 5：要在其中找出「同键多标题」的样本组，
    # 而那种组合在全量 42 组里只有 1 组，只看前 5 条必然找不到。
    res = fetch_json(cdp, args.api + '/alerts/groups?page=1&size=100')
    if not isinstance(res, dict) or res.get('status') != 200:
        check(False, '归并接口返回 200', str(res)[:300])
        return 1
    check(True, '归并接口返回 200')
    recs = ((res.get('body') or {}).get('data') or {}).get('records') or []
    total_groups = ((res.get('body') or {}).get('data') or {}).get('total')
    check(len(recs) > 0, '归并结果非空（否则后续无从验证）', f'total={total_groups}')
    if not recs:
        return 1

    # 挑「同一终端 + 同一类型下有多个不同标题」的那一组来做主验证。
    #
    # 这是本脚本最关键的选样规则，踩过坑：起初随手取 occurrences 最大的一组
    # （基线偏差 297 次），结果把 title 条件整个删掉、只留 agent+type，
    # 断言依然全绿 —— 因为那个 agent+type 组合下本来就只有一个标题，
    # 加不加 title 条件查询结果一模一样。等于用"数据恰好没有区分度"证明了代码正确。
    # 换成 INTRUSION_TRACE 这种「发现1/2/3/4项异常」并存的样本后，
    # 漏掉 title 会立刻返回 4 个标题的总和，与 occurrences 对不上，断言才会真红。
    multi = {}
    for g in recs:
        multi.setdefault((g.get('agentId'), g.get('threatType')), []).append(g)
    ambiguous = [v for v in multi.values() if len(v) > 1]
    if ambiguous:
        # 多标题组里取次数最多的那条，既有多标题区分度、又有足够条数验证分页
        ev = max(ambiguous[0], key=lambda x: x.get('occurrences') or 0)
        print(f"  选用「同键多标题」样本组（{len(ambiguous[0])} 个标题，"
              f"可检出漏掉 title 条件的错误）")
    else:
        ev = max(recs, key=lambda x: x.get('occurrences') or 0)

    print(f"  选中事件：{ev.get('title')}")
    print(f"  终端={ev.get('agentId')} 类型={ev.get('threatType')} "
          f"次数={ev.get('occurrences')} 活跃={ev.get('activeDays')}天")

    print()
    print('=' * 78)
    print('3. 明细接口：条数必须等于归并次数')
    print('=' * 78)
    q = (
        f"{args.api}/alerts/groups/members"
        f"?agentId={ev.get('agentId')}&threatType={ev.get('threatType')}"
        f"&title={urllib_quote(ev.get('title') or '')}&page=1&size=100"
    )
    m = fetch_json(cdp, q)
    check(isinstance(m, dict) and m.get('status') == 200,
          '明细接口返回 200', str(m)[:300])
    if not (isinstance(m, dict) and m.get('status') == 200):
        return 1

    mdata = (m.get('body') or {}).get('data') or {}
    members = mdata.get('records') or []
    mtotal = mdata.get('total')

    # 核心断言：这就是用户眼睛看到的"写 193 次、点开只有 1 条"
    check(mtotal == ev.get('occurrences'),
          '明细条数 == 归并显示的出现次数',
          f"归并={ev.get('occurrences')} 明细total={mtotal}")
    check(len(members) == min(100, mtotal or 0),
          '首屏返回条数与 total 自洽',
          f"records={len(members)} total={mtotal}")

    # 明细必须都属于同一个事件，否则"次数"统计的不是同一件事
    bad = []
    for r in members:
        if (r.get('agentId') != ev.get('agentId')
                or r.get('threatType') != ev.get('threatType')
                or r.get('title') != ev.get('title')):
            bad.append({k: r.get(k) for k in ('agentId', 'threatType', 'title')})
    check(len(bad) == 0, '明细全部属于同一归并键（agent+type+title）',
          str(bad[:2]))

    # 时间倒序：运维点进事件先看"最近这次是什么时候"
    times = [str(r.get('createdAt') or '') for r in members]
    check(times == sorted(times, reverse=True),
          '明细按发现时间倒序',
          str(times[:3]))

    # 首末时间必须与归并汇总对得上
    if times:
        check(times[0].replace('T', ' ')[:19] == str(ev.get('lastSeen') or '').replace('T', ' ')[:19],
              '明细首条 == 归并的最近出现时间',
              f"{times[0]} vs {ev.get('lastSeen')}")

    # 缺任一归并键必须被拒，而不是把整台终端都返回
    miss = fetch_json(cdp, f"{args.api}/alerts/groups/members?agentId={ev.get('agentId')}")
    miss_body = (miss.get('body') or {}) if isinstance(miss, dict) else {}
    ok_miss = (miss.get('status') != 200) or (miss_body.get('code') not in (200, None))
    check(ok_miss, '缺少归并键时拒绝返回（不放宽成整台终端）',
          f"status={miss.get('status') if isinstance(miss, dict) else '?'}")

    print()
    print('=' * 78)
    print('4. 界面：切到「按事件」并打开详情弹窗')
    print('=' * 78)
    # 路由是 createWebHistory（history 模式），不是 hash 模式。
    # 改 location.hash 只会得到 /dashboard#/alerts 这种"当前页 + 无用片段"，
    # 页面不会切走 —— 断言会卡在这里，看起来像"告警页没渲染"。
    # 正确做法是在 SPA 内部走 router：整页 navigate 会清空 Pinia 状态被守卫踢回登录页。
    nav = js(cdp, """
    (() => {
      const app = document.querySelector('#app');
      if (!app || !app.__vue_app__) return 'no-app';
      const router = app.__vue_app__.config.globalProperties.$router;
      if (!router) return 'no-router';
      router.push('/alerts');
      return 'pushed';
    })()
    """)
    print(f'  路由跳转：{nav}')
    if nav != 'pushed':
        # 兜底：点左侧菜单
        js(cdp, """
        (() => {
          const nodes = [...document.querySelectorAll('a, li, span, div')];
          const t = nodes.find(e => (e.innerText || '').trim() === '威胁告警'
                                    && e.getBoundingClientRect().width > 0);
          if (t) t.click();
          return 'ok';
        })()
        """)
    ok = wait_for(cdp, "!!document.querySelector('.view-switch')", timeout=30)
    if ok:
        # 元素存在还不够：路由切换的过渡可能还停在 enter-from（opacity:0）。
        # 等它真正可见，否则后续点击会打在一个"看不见"的表上。
        ok = wait_for(
            cdp,
            "(() => { const el = document.querySelector('.view-switch');"
            "if (!el) return false;"
            "return +getComputedStyle(el.closest('main.content-viewport > *') || el).opacity > 0.9; })()",
            timeout=15)
    if not ok:
        # 失败时把现场打出来：只报"没渲染"会让人以为是组件坏了，
        # 实际常见原因是路由还在懒加载、或停在别的页面
        diag = js(cdp, """
        (() => ({
          url: location.href,
          h3: [...document.querySelectorAll('h3')].map(x => x.innerText).join(' | '),
          switch: document.querySelectorAll('.view-switch').length,
          tables: document.querySelectorAll('.el-table').length,
          text: document.body.innerText.slice(0, 200),
        }))()
        """)
        print(f'  诊断：{diag}')
    check(ok, '告警页渲染完成（视图切换存在）')
    if not ok:
        return 1

    # 点「按事件」：用 radio 的 label 文案定位，不依赖组件内部 DOM 结构
    clicked = js(cdp, """
    (() => {
      const labs = [...document.querySelectorAll('.view-switch .el-radio-button')];
      const b = labs.find(x => /按事件/.test(x.innerText || ''));
      if (!b) return 'no-btn:' + labs.map(x => x.innerText).join('|');
      (b.querySelector('input') || b).click();
      return 'clicked';
    })()
    """)
    check(clicked == 'clicked', '切到「按事件」视图', str(clicked))
    # 等行真的渲染出来。只等 occur-badge 会踩早：徽标随第一帧出现，
    # 而行（含标题、按钮）可能还没挂载完，读到的是空数组。
    ok = wait_for(
        cdp,
        "document.querySelectorAll('.el-table__body tr').length > 0"
        " && !!document.querySelector('.el-table__body .occur-badge')",
        timeout=30)
    check(ok, '归并视图加载完成（出现次数徽标 + 数据行）')

    rows = js(cdp, """
    (() => {
      const trs = [...document.querySelectorAll('.el-table__body tr')];
      return trs.slice(0, 5).map(tr => {
        const badge = tr.querySelector('.occur-badge');
        const t = tr.querySelector('.event-title-text');
        return { title: t ? t.innerText.trim() : '', occ: badge ? badge.innerText.trim() : '' };
      });
    })()
    """)
    print(f'  归并前几行：{rows}')
    check(isinstance(rows, list) and len(rows) > 0, '归并表格有数据行')
    if not isinstance(rows, list) or not rows:
        return 1
    shot(cdp, 'event-01-group-view')

    # 点第一行的「详情」——它必须打开**事件**详情，而不是一条告警情报
    opened = js(cdp, """
    (() => {
      const tr = document.querySelector('.el-table__body tr');
      if (!tr) return 'no-row';
      const btns = [...tr.querySelectorAll('button')];
      const b = btns.find(x => /详情/.test(x.innerText || ''));
      if (!b) return 'no-btn:' + btns.map(x => x.innerText).join('|');
      b.click();
      return 'clicked';
    })()
    """)
    check(opened == 'clicked', '点击归并行的「详情」', str(opened))

    ok = wait_for(cdp, "document.body.innerText.includes('事件明细')", timeout=30)
    check(ok, '打开的是「事件详情」（含事件明细区块）')
    # 标题必须叫「事件详情」。若还叫「告警情报详情」，说明点开的仍是单条代表告警
    titles = js(cdp, """
    (() => [...document.querySelectorAll('.el-dialog__title')]
        .map(e => e.innerText.trim()).filter(Boolean))()
    """)
    print(f'  可见弹窗标题：{titles}')
    check(isinstance(titles, list) and '事件详情' in titles,
          '弹窗标题为「事件详情」', str(titles))

    # 汇总条上的「累计发生」必须等于表格里实际渲染的明细条数关系：
    # 首屏只显示一页，所以断言的是 total 徽标而不是行数
    #
    # 必须先等明细表真的渲染出行，否则测的是"弹窗刚挂载"那一刻：
    # showEventDetail() 打开弹窗后是异步 loadEventMembers()，
    # 弹窗 DOM 先出现（汇总条来自归并行、立刻就有），表格要等接口回包。
    # 不等就会读到 rowCount=0、tags=[]，而紧接着点「证据」时数据已到、反而 PASS
    # —— 同一份 DOM 两次测量互相矛盾，说明是取样时机错，不是页面缺陷。
    ready = wait_for(cdp, """
    (() => {
      const dlg = [...document.querySelectorAll('.el-dialog__body')]
        .find(d => (d.innerText || '').includes('事件明细'));
      if (!dlg) return false;
      return dlg.querySelectorAll('.event-member-table .el-table__body tr').length > 0
          && !!dlg.querySelector('.evidence-title .el-tag');
    })()
    """)
    check(ready, '事件明细加载完成（表格有行 + 条数徽标）')

    # 选择器要用 .el-dialog__body 而不是 .el-dialog：
    # el-dialog 的 DOM 是 .el-dialog > .el-dialog__body，而 Element 会在
    # 外层再包一层带 .el-dialog 类名的容器，于是 [].find() 可能拿到外壳，
    # 外壳的 querySelectorAll 里查不到 .event-member-table（表格在 body 里）。
    # 表现为"手工看有 10 行、脚本读到 0 行"这种假失败。
    ui = js(cdp, """
    (() => {
      const dlg = [...document.querySelectorAll('.el-dialog__body')]
        .find(d => (d.innerText || '').includes('事件明细'));
      if (!dlg) return { err: 'no-dialog-body' };
      const nums = [...dlg.querySelectorAll('.summary-cell')].map(c => ({
        num: (c.querySelector('.summary-num') || {}).innerText || '',
        label: (c.querySelector('.summary-label') || {}).innerText || '',
      }));
      const tag = [...dlg.querySelectorAll('.evidence-title .el-tag')]
        .map(e => e.innerText.trim());
      const rowCount = dlg.querySelectorAll('.event-member-table .el-table__body tr').length;
      const sumDiff = !!dlg.querySelector('.sum-diff');
      return { nums, tag, rowCount, sumDiff };
    })()
    """)
    print(f'  事件详情度量：{ui}')
    if isinstance(ui, dict) and 'err' not in ui:
        labels = [x['label'] for x in ui.get('nums') or []]
        for need in ('累计发生', '待处理', '活跃天数', '最高级别', '首次出现', '最近出现'):
            check(need in labels, f'汇总条包含「{need}」', str(labels))
        check(ui.get('rowCount', 0) > 0, '明细表格渲染出数据行',
              f"rowCount={ui.get('rowCount')}")
        # 汇总与明细一致时不该出现不一致提示
        check(ui.get('sumDiff') is False,
              '条数与汇总一致时不显示不一致警告', str(ui.get('sumDiff')))
        tags = ui.get('tag') or []
        check(any('共' in t for t in tags), '明细区显示总条数徽标', str(tags))
    shot(cdp, 'event-02-detail-dialog')

    # 从明细里再点「证据」应钻进单条告警情报（两层弹窗是设计意图，不是 bug）
    drill = js(cdp, """
    (() => {
      const dlg = [...document.querySelectorAll('.el-dialog')]
        .find(d => (d.innerText || '').includes('事件明细'));
      if (!dlg) return 'no-dialog';
      const b = [...dlg.querySelectorAll('.event-member-table button')]
        .find(x => /证据/.test(x.innerText || ''));
      if (!b) return 'no-btn';
      b.click();
      return 'clicked';
    })()
    """)
    check(drill == 'clicked', '明细行内的「证据」按钮可点', str(drill))
    ok = wait_for(cdp, "document.body.innerText.includes('证据明细')", timeout=25)
    check(ok, '钻入单条告警的完整情报（证据明细区块）')
    shot(cdp, 'event-03-member-evidence')

    print()
    print('=' * 78)
    print(f'结果：{PASS} 通过 / {FAIL} 失败')
    if FAILURES:
        for f in FAILURES:
            print('  - ' + f)
    print(f'截图目录：{SHOT_DIR}')
    print('=' * 78)
    return 0 if FAIL == 0 else 1


def urllib_quote(s):
    from urllib.parse import quote
    return quote(str(s), safe='')


if __name__ == '__main__':
    sys.exit(main())
