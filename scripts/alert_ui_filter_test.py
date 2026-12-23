"""
告警列表页筛选区与条件回显的界面自检（真实 Chrome + 真实后端）。

为什么需要它
------------
筛选条件的"能用"分两层：
  1. 后端 SQL 正确 —— 已由 AlertQuerySqlCheck.java 与 alert_query_e2e.py 覆盖；
  2. 界面上控件真的渲染出来、输入后请求真的带上了参数、结果条数真的变了。
第 2 层只能看真实渲染结果。特别是本次筛选区从 5 个控件扩到 9 个，
在 1600px 宽度下是否换行错位、日期范围选择器是否溢出，都只有眼见为实。

流程
----
  1. 打开 /login，用测试账号登录；
  2. 进 /threat（告警列表）；
  3. 截图筛选区，检查控件数量与关键文案；
  4. 输入关键词并点查询，核对"当前条件"回显出现、条数变化；
  5. 点重置，核对回显消失、条数恢复。

用法
----
    python scripts/alert_ui_filter_test.py --user-file artifacts/creds/admin.txt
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
    # cdp.py 的方法名是 shot/ev（不是 screenshot/evaluate）
    cdp.shot(path)
    SHOTS.append(path)
    return path


def js(cdp, expr, timeout=30):
    """
    执行 JS 并返回结果值（cdp.py 的入口方法名是 ev）。

    异常不向上抛，而是返回以 'ERR:' 开头的字符串。
    理由：界面自检里单条断言失败（元素还没渲染、被条件分支跳过）很常见，
    让它中断整个脚本，会让"后面 20 项本来能过"的结果全部丢失，
    反而看不出整体状况。
    """
    try:
        return cdp.ev(expr)
    except Exception as e:
        return 'ERR:' + str(e)[:200]


def wait_for(cdp, expr, timeout=25, interval=0.4):
    """轮询等待表达式为真，返回是否成功"""
    end = time.time() + timeout
    while time.time() < end:
        try:
            if js(cdp, expr):
                return True
        except Exception:
            pass
        time.sleep(interval)
    return False


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://127.0.0.1:5273')
    ap.add_argument('--user-file', default='artifacts/creds/admin.txt')
    ap.add_argument('--port', type=int, default=9555)
    args = ap.parse_args()

    base = args.base.rstrip('/')
    if not os.path.exists(args.user_file):
        print('缺少账号文件：' + args.user_file)
        return 2
    with open(args.user_file, encoding='utf-8') as f:
        lines = [x.strip() for x in f.read().splitlines() if x.strip()]
    user, pw = lines[0], lines[1]

    cdp = CDP(port=args.port, url_contains='127.0.0.1')

    print('=' * 78)
    print('1. 打开登录页并登录')
    print('=' * 78)
    # 令牌存在时访问 /login 会被守卫直接送回工作台，此时页面里根本没有登录按钮。
    # 先清空本地令牌，保证每次都是真实的登录流程（否则"点登录按钮"必然失败）。
    cdp.navigate(base + '/login', wait=1.0)
    js(cdp, "localStorage.clear(); sessionStorage.clear(); 'cleared'")
    cdp.navigate(base + '/login')
    ok = wait_for(cdp, "document.querySelectorAll('input').length >= 2", timeout=25)
    check(ok, '登录页渲染出输入框')
    shot(cdp, '01-login')

    # 用真实 DOM 事件填表：直接改 value 不会触发 Vue 的 v-model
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
      // 文案是「安全登入系统」—— 用的是"登入"不是"登录"，
      // 只匹配 /登录/ 会漏掉（首版就踩了，表现为点了没反应但报"已登录"）
      const b = btns.find(x => /登[录入]|login|sign\\s*in/i.test(x.innerText || ''));
      if (!b) return 'no-button:' + btns.map(x => x.innerText).join('|');
      b.click();
      return 'clicked';
    })()
    """
    r = js(cdp, click_login)
    check(r == 'clicked', '点击登录按钮', str(r))

    # 判定依据只能是"拿到令牌"。首版用"URL 不含 login"判断，而登录前
    # 页面就在 /login 且 hash 为空 —— 那个条件恒为真，于是登录失败也报 PASS。
    # 令牌键名实际是 accessToken（refreshToken 另存），换名字时这里要及时跟进。
    ok = wait_for(cdp, "(localStorage.getItem('accessToken')||localStorage.getItem('token')||'').length > 20",
                  timeout=30)
    tok = js(cdp, "localStorage.getItem('accessToken') || localStorage.getItem('token') || ''")
    check(ok and isinstance(tok, str) and len(tok) > 20,
          '登录成功（localStorage 中存在令牌）',
          f'token 长度={len(tok) if isinstance(tok, str) else "?"}')

    print()
    print('=' * 78)
    print('2. 进入告警列表页')
    print('=' * 78)
    # 不能用 cdp.navigate(base + '/threat') 整页刷新：
    # 本项目的路由是 hash 模式（/login#/threat），整页导航会丢掉 hash，
    # 且刷新后 Pinia 状态清空，守卫立刻把未鉴权的页面踢回 /login。
    # 正确做法是在 SPA 内部改 hash，让路由守卫按正常流程放行。
    cur = js(cdp, "location.href")
    print(f'  登录后落脚：{cur}')
    js(cdp, "location.hash = '#/threat'")
    ok = wait_for(cdp, "!!document.querySelector('.elite-filter-form')", timeout=30)
    if not ok:
        # 兜底：按菜单文字点进去（路由名可能与 hash 不一致）
        click_menu = """
        (() => {
          const nodes = [...document.querySelectorAll('a, li, span, div')];
          const t = nodes.find(e => (e.innerText || '').trim() === '威胁告警'
                                    && e.getBoundingClientRect().width > 0);
          if (t) { t.click(); return 'clicked'; }
          return 'no-menu';
        })()
        """
        print('  hash 跳转未生效，尝试点菜单：' + str(js(cdp, click_menu)))
        ok = wait_for(cdp, "!!document.querySelector('.elite-filter-form')", timeout=25)
    check(ok, '筛选表单渲染完成')
    time.sleep(1.5)
    shot(cdp, '02-alert-list')

    print()
    print('=' * 78)
    print('3. 筛选控件齐全性')
    print('=' * 78)
    labels = js(cdp, """
    (() => {
      const form = document.querySelector('.elite-filter-form');
      if (!form) return [];
      return [...form.querySelectorAll('.el-form-item__label')]
        .map(e => (e.innerText || '').trim()).filter(Boolean);
    })()
    """)
    labels = labels or []
    print(f'  实际标签：{labels}')
    for need in ('关键词', '威胁级别', '处理状态', '告警类型', '受影响终端',
                 '所属单位', '责任人', '发现时间'):
        check(need in labels, f'筛选区包含「{need}」')

    # 日期范围选择器是否真的存在（本次新增，最容易因权限/版本差异丢失）
    has_range = js(cdp, "!!document.querySelector('.elite-date-range')")
    check(bool(has_range), '渲染出日期范围选择器')

    # 布局：筛选区不得横向溢出容器（溢出会导致右侧按钮被裁掉）
    overflow = js(cdp, """
    (() => {
      const form = document.querySelector('.elite-filter-form');
      if (!form) return { err: 'no-form' };
      const card = form.closest('.bento-card') || form.parentElement;
      return {
        formScroll: form.scrollWidth,
        formClient: form.clientWidth,
        cardScroll: card.scrollWidth,
        cardClient: card.clientWidth,
      };
    })()
    """)
    print(f'  布局度量：{overflow}')
    if isinstance(overflow, dict) and 'formScroll' in overflow:
        check(overflow['formScroll'] <= overflow['formClient'] + 2,
              '筛选区无横向溢出（右侧按钮不被裁切）',
              f"{overflow['formScroll']} vs {overflow['formClient']}")
        check(overflow['cardScroll'] <= overflow['cardClient'] + 2,
              '卡片无横向溢出',
              f"{overflow['cardScroll']} vs {overflow['cardClient']}")

    # 查询/重置按钮必须在视口内可见
    btn_visible = js(cdp, """
    (() => {
      const form = document.querySelector('.elite-filter-form');
      if (!form) return null;
      const btn = [...form.querySelectorAll('button')]
        .find(b => /查询/.test(b.innerText || ''));
      if (!btn) return { found: false };
      const r = btn.getBoundingClientRect();
      return { found: true, top: r.top, bottom: r.bottom, left: r.left, right: r.right,
               vw: window.innerWidth };
    })()
    """)
    print(f'  查询按钮位置：{btn_visible}')
    if isinstance(btn_visible, dict) and btn_visible.get('found'):
        check(btn_visible['right'] <= btn_visible['vw'] + 1
              and btn_visible['left'] >= 0,
              '查询按钮完整落在视口内',
              f"left={btn_visible['left']} right={btn_visible['right']} vw={btn_visible['vw']}")

    print()
    print('=' * 78)
    print('4. 输入关键词 → 查询 → 结果与回显')
    print('=' * 78)

    before = js(cdp, "document.querySelector('.count-badge')?.innerText || ''")
    print(f'  查询前：{before}')
    # 等到表格行数等于"共 N 个记录"里的 N（或至少 >0）再取基线。
    # 首版直接读 count-badge，但 mounted 时的首个请求可能还没回来，
    # 读到的是占位"共 0 个记录"，后续比较就全错位了。
    wait_for(cdp, """
    (() => {
      const t = document.querySelector('.count-badge')?.innerText || '';
      const n = parseInt((t.match(/\\d+/) || ['0'])[0], 10);
      const rows = document.querySelectorAll('.elite-table .el-table__body tr').length;
      return n > 0 && rows > 0;
    })()
    """, timeout=20)
    before = js(cdp, "document.querySelector('.count-badge')?.innerText || ''")
    print(f'  查询前（等加载完成）：{before}')

    def num_of(s):
        digits = ''.join(ch for ch in str(s) if ch.isdigit())
        return int(digits) if digits else None

    n_before = num_of(before)

    set_kw = """
    (() => {
      const form = document.querySelector('.elite-filter-form');
      const el = form && form.querySelector('.filter-kw input');
      if (!el) return 'no-input';
      const setter = Object.getOwnPropertyDescriptor(
        window.HTMLInputElement.prototype, 'value').set;
      setter.call(el, 'FIXTURE');
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return 'ok';
    })()
    """
    check(js(cdp, set_kw) == 'ok', '在关键词框输入 FIXTURE')

    # 点查询
    click_query = """
    (() => {
      const form = document.querySelector('.elite-filter-form');
      const btn = [...form.querySelectorAll('button')]
        .find(b => /查询/.test(b.innerText || ''));
      if (!btn) return 'no-btn';
      btn.click();
      return 'clicked';
    })()
    """
    check(js(cdp, click_query) == 'clicked', '点击查询按钮')

    ok = wait_for(cdp, "!!document.querySelector('.active-filters')", timeout=20)
    check(ok, '出现「当前条件」回显区')
    chips = js(cdp, """
    (() => [...document.querySelectorAll('.active-chip')]
        .map(e => (e.innerText || '').trim()))()
    """) or []
    print(f'  回显条件：{chips}')
    check(any('FIXTURE' in c for c in chips), '回显里包含关键词 FIXTURE', str(chips))

    after = js(cdp, "document.querySelector('.count-badge')?.innerText || ''")
    print(f'  查询后（立即）：{after}')

    # 等异步请求返回：条数必须真的**变了**且小于筛选前。
    # 只判 "n>0 && rows>0" 是不够的 —— 陈旧数据同样满足，等待会立刻返回，
    # 于是读到上一轮的 281（这是首版 281->281 假失败的真实原因）。
    end = time.time() + 25
    while time.time() < end:
        n = num_of(js(cdp, "document.querySelector('.count-badge')?.innerText || ''"))
        if n is not None and n_before is not None and n < n_before:
            break
        time.sleep(0.4)
    after = js(cdp, "document.querySelector('.count-badge')?.innerText || ''")
    print(f'  查询后（等加载完成）：{after}')
    shot(cdp, '03-filtered')

    n_before, n_after = num_of(before), num_of(after)
    check(n_before is not None and n_after is not None and n_after < n_before,
          '结果为条数严格减少（筛选真的生效）',
          f'{n_before} -> {n_after}')

    rows_ok = js(cdp, """
    (() => {
      const rows = [...document.querySelectorAll('.elite-table .el-table__body tr')];
      if (!rows.length) return { rows: 0 };
      const bad = rows.filter(r => !/FIXTURE/.test(r.innerText || '')).length;
      return { rows: rows.length, bad };
    })()
    """)
    print(f'  结果行：{rows_ok}')
    if isinstance(rows_ok, dict) and rows_ok.get('rows'):
        check(rows_ok.get('bad') == 0,
              '结果每一行都包含 FIXTURE（关键词筛选无遗漏匹配）',
              f"{rows_ok.get('bad')} 行不含")

    print()
    print('=' * 78)
    print('5. 重置 → 回显消失、条数恢复')
    print('=' * 78)
    click_reset = """
    (() => {
      const form = document.querySelector('.elite-filter-form');
      const btn = [...form.querySelectorAll('button')]
        .find(b => /重置/.test(b.innerText || ''));
      if (!btn) return 'no-btn';
      btn.click();
      return 'clicked';
    })()
    """
    check(js(cdp, click_reset) == 'clicked', '点击重置按钮')

    ok = wait_for(cdp, "!document.querySelector('.active-filters')", timeout=20)
    check(ok, '「当前条件」回显区消失')
    # 重置会触发重新查询。等待条件必须是"条数回到 n_before"，
    # 而不是"n>0 且 rows>0" —— 后者被筛选后的 10 条就满足了，会立刻返回。
    end = time.time() + 25
    while time.time() < end:
        if num_of(js(cdp, "document.querySelector('.count-badge')?.innerText || ''")) == n_before:
            break
        time.sleep(0.4)
    after_reset = js(cdp, "document.querySelector('.count-badge')?.innerText || ''")
    print(f'  重置后：{after_reset}')
    check(num_of(after_reset) == n_before,
          '条数恢复到查询前', f'{n_before} vs {num_of(after_reset)}')
    shot(cdp, '04-reset')

    print()
    print('=' * 78)
    print('6. 条件回显可否单独清除')
    print('=' * 78)
    # 再筛一次，然后点回显上的 ×
    js(cdp, set_kw)
    js(cdp, click_query)
    wait_for(cdp, "!!document.querySelector('.active-chip')", timeout=15)
    n_chip = js(cdp, "document.querySelectorAll('.active-chip').length") or 0
    check(n_chip >= 1, '重新筛选后有回显胶囊', f'{n_chip} 个')
    close_one = """
    (() => {
      const chip = document.querySelector('.active-chip');
      if (!chip) return 'no-chip';
      const x = chip.querySelector('.el-icon, .el-tag__close, svg');
      if (!x) return 'no-close';
      x.dispatchEvent(new MouseEvent('click', { bubbles: true }));
      return 'closed';
    })()
    """
    r = js(cdp, close_one)
    print(f'  关闭结果：{r}')
    if r == 'closed':
        ok = wait_for(cdp, "document.querySelectorAll('.active-chip').length === 0", timeout=15)
        check(ok, '点 × 后该条件被清除并重新查询')

    print()
    print('=' * 78)
    print(f'通过 {PASS} 项，失败 {FAIL} 项')
    print(f'截图：{len(SHOTS)} 张，位于 {SHOT_DIR}')
    if FAIL:
        print('\n失败明细：')
        for f in FAILURES:
            print('  - ' + f)
        return 1
    print('全部通过：控件齐全、布局无溢出、筛选生效、回显与重置正确')
    return 0


if __name__ == '__main__':
    sys.exit(main())
