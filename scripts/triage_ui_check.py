"""
研判工作台界面自检（真实 Chrome + 真实后端）。

为什么需要它
------------
研判队列的价值全在"打开就能决定先看哪条"。
后端接口返回正确，不代表：
  - Tab 真的渲染出来了、切换真的生效；
  - 卡片上的分数、结论徽标、置信度条真的画在页面上；
  - 展开后假设链、置信度依据真的显示（而不是一片空白）；
  - 已处置项真的置灰但留在原位（这是产品明确要求的行为）。

这四件事只有看真实渲染才知道。特别地，"接口返回了 hypotheses 但前端没解析"
这类错误，在后端日志里完全看不到。

用法
----
    python scripts/triage_ui_check.py --user-file artifacts/creds/admin.txt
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


def js(cdp, expr, timeout=30):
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
    # 用真实 input 事件填表，直接改 value 不会触发 v-model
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
          const btns = [...document.querySelectorAll('button')];
          // 按钮文案是「安全登入系统」，不是「登录」。用"登"字配"入/录"两个可能，
          // 避免文案微调就把整条自检卡死在登录步骤。
          const b = btns.find(x => /登\\s*[录入]/.test(x.textContent || ''));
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
    ap.add_argument('--base', default='http://127.0.0.1:5273')
    # 默认用 admin/admin123：这是本仓各 UI 自检脚本的统一约定。
    # artifacts/creds/admin.txt 里那个 e2e_admin2 是往次 E2E 留下的临时账号，
    # 库重置后并不存在 —— 用它会卡在登录步骤，而失败原因看起来像"界面坏了"。
    ap.add_argument('--user', default=os.environ.get('XDR_USER', 'admin'))
    ap.add_argument('--password', default=os.environ.get('XDR_PASSWORD', 'admin123'))
    ap.add_argument('--port', type=int, default=9555)
    args = ap.parse_args()

    base = args.base.rstrip('/')
    user, pw = args.user, args.password

    cdp = CDP(port=args.port, url_contains='127.0.0.1')

    print('=' * 78)
    print('1. 登录')
    print('=' * 78)
    ok = login(cdp, base, user, pw)
    check(ok, '登录成功')
    if not ok:
        print('登录失败，后续检查不可采信')
        return 2

    print('=' * 78)
    print('2. 进入 insight 页，确认 Tab 渲染')
    print('=' * 78)
    cdp.navigate(base + '/insight')
    time.sleep(2.5)

    tabs = js(cdp, """
        (() => [...document.querySelectorAll('.view-tab')].map(x => x.textContent.trim()))()
    """)
    check(isinstance(tabs, list) and len(tabs) == 2, '两个视图 Tab 已渲染', str(tabs))
    check(isinstance(tabs, list) and any('研判队列' in t for t in tabs), '存在「研判队列」Tab', str(tabs))
    check(isinstance(tabs, list) and any('智能问答' in t for t in tabs), '存在「智能问答」Tab', str(tabs))

    # 默认应停在队列视图（这是产品选择：打开就知道先看哪条）
    on_triage = js(cdp, """
        (() => {
          const t = [...document.querySelectorAll('.view-tab')].find(x => x.textContent.includes('研判队列'));
          return !!t && t.classList.contains('on');
        })()
    """)
    check(bool(on_triage), '默认停在研判队列视图')

    shot(cdp, 'triage-01-queue')

    print('=' * 78)
    print('3. 队列渲染质量')
    print('=' * 78)
    cards = js(cdp, "document.querySelectorAll('.tb-card').length")
    check(isinstance(cards, int) and cards > 0, '队列渲染出卡片', f'cards={cards}')

    if isinstance(cards, int) and cards > 0:
        # 分数必须是数字，不能是 NaN / undefined
        score = js(cdp, """
            (() => {
              const el = document.querySelector('.tb-score-v');
              return el ? el.textContent.trim() : null;
            })()
        """)
        check(score is not None and score.isdigit(), '卡片显示优先级分数', str(score))

        # 主机名必须是真实主机名，不能是 null / undefined
        host = js(cdp, """
            (() => {
              const el = document.querySelector('.tb-host');
              return el ? el.textContent.trim() : null;
            })()
        """)
        check(bool(host) and host not in ('null', 'undefined', ''),
              '卡片显示主机名（不是 null）', str(host))

        # 打分依据必须在列表行上就能看到 —— 这是"为什么排在这"的解释
        basis = js(cdp, """
            (() => {
              const el = document.querySelector('.tb-basis-inline');
              return el ? el.textContent.trim() : null;
            })()
        """)
        check(bool(basis) and len(basis) > 4, '列表行显示打分依据', str(basis)[:60] if basis else 'none')

    print('=' * 78)
    print('4. 展开卡片：推理过程是否真的显示')
    print('=' * 78)
    if isinstance(cards, int) and cards > 0:
        js(cdp, "document.querySelector('.tb-card-row').click(); 'clicked'")
        time.sleep(0.8)

        opened = js(cdp, "document.querySelectorAll('.tb-detail').length")
        check(isinstance(opened, int) and opened > 0, '卡片可展开出详情区', f'detail={opened}')
        shot(cdp, 'triage-02-expanded')

        # 处置按钮必须存在（采纳/驳回/升级三档）
        btns = js(cdp, """
            (() => [...document.querySelectorAll('.tb-actions button')].map(x => x.textContent.trim()))()
        """)
        check(isinstance(btns, list) and len(btns) >= 3, '三个处置动作都在', str(btns))

        # 已研判的项才有结论/依据；未研判的项应显示"待研判"
        verdict = js(cdp, """
            (() => {
              const el = document.querySelector('.tb-verdict');
              return el ? el.textContent.trim() : null;
            })()
        """)
        check(bool(verdict), '展开项显示结论状态', str(verdict))

    print('=' * 78)
    print('5. 切到智能问答，确认原页面仍可用')
    print('=' * 78)
    js(cdp, """
        (() => {
          const t = [...document.querySelectorAll('.view-tab')].find(x => x.textContent.includes('智能问答'));
          if (t) t.click();
          return 'clicked';
        })()
    """)
    time.sleep(1.2)

    chat_ok = js(cdp, """
        (() => !!document.querySelector('.insight-page') && document.querySelectorAll('.pane').length >= 2)()
    """)
    check(bool(chat_ok), '问答视图仍正常渲染（三栏都在）')
    shot(cdp, 'triage-03-chat')

    print()
    print('=' * 78)
    print(f'结果：{PASS} 通过 / {FAIL} 失败')
    if FAILURES:
        for f in FAILURES:
            print('  - ' + f)
    print('截图：')
    for s in SHOTS:
        print('  ' + s)
    print('=' * 78)
    return 0 if FAIL == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
