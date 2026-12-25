"""总览页取数失败可见性验证（v2.20.1）。

<h3>要证明什么</h3>
原来 `fetchData()` 的四个 catch 全是空的：接口挂了页面**不报错**，卡片数字停在 0，
和"系统里真的没有资产"长得一模一样。运维看到"资产总数 0"会去查资产录入，
而真实原因是接口 500——排查方向被彻底带偏。这个脚本要证明：

  1. 正常情况：无横幅（不能把成功也当失败，否则就是狼来了）
  2. 失败情况：横幅出现，且**点名**是哪几块没取到（不是笼统说"出错了"）
  3. 失败时**不许**再加一条 toast（拦截器已经弹过了，重复提示会把页面糊住）
  4. 恢复后横幅自动消失（不能永久挂着变成噪音）

<h3>怎么造失败</h3>
在页面脚本执行前注入 `Page.addScriptToEvaluateOnNewDocument`，重写
`XMLHttpRequest.prototype.open/send`：命中指定 URL 时**不发出请求、直接触发 error 事件**。
axios 在浏览器默认走 XHR adapter，所以它收到的是真实的网络层错误，
走的是产品代码里同一个 catch 分支——不是在前端塞一个假标志位。

<h3>为什么不对 dev server 断网或停后端</h3>
断网会让整个页面（连静态资源、登录态校验）一起失败，页面根本渲染不出来，
就验不到"横幅在页面上出现"这件事。精确拦两个 URL 才能把"某块数据失败"
和"整页崩了"区分开——而这正是本功能要解决的问题。
"""
import sys
import time

sys.path.insert(0, 'scripts')
from cdp import CDP  # noqa: E402

PASS = 0
FAIL = 0
BASE = 'http://localhost:5173'

# 要打的失败标记：注入脚本读这个键决定拦不拦
FAIL_FLAG = '__xdr_fail_stats__'


def check(ok, label, detail=''):
    global PASS, FAIL
    if ok:
        PASS += 1
        print(f'PASS {label}' + (f'  [{detail}]' if detail else ''))
    else:
        FAIL += 1
        print(f'FAIL {label}' + (f'  [{detail}]' if detail else ''))


def poll(fn, timeout=25, interval=0.4):
    """等条件成立。首屏 5 个并发请求 + 图表渲染，固定 sleep 不可靠。"""
    end = time.time() + timeout
    last = None
    while time.time() < end:
        try:
            last = fn()
        except Exception:
            last = None
        if last:
            return last
        time.sleep(interval)
    return last


def inject_breaker(c):
    """注入 XHR 拦截器。只在 sessionStorage 标记存在时生效，便于恢复。"""
    script = """
    (function () {
      var TARGETS = ['/assets/stats', '/alerts/stats'];
      var origOpen = XMLHttpRequest.prototype.open;
      var origSend = XMLHttpRequest.prototype.send;
      XMLHttpRequest.prototype.open = function (m, url) {
        this.__xdrUrl = String(url || '');
        return origOpen.apply(this, arguments);
      };
      XMLHttpRequest.prototype.send = function () {
        var url = this.__xdrUrl || '';
        var shouldFail = sessionStorage.getItem('__xdr_fail_stats__') === '1'
          && TARGETS.some(function (t) { return url.indexOf(t) !== -1; });
        if (shouldFail) {
          var self = this;
          // 异步触发，模拟真实请求失败的时序：axios 先挂好监听再收到 error
          setTimeout(function () {
            try {
              Object.defineProperty(self, 'readyState', {value: 4, configurable: true});
              Object.defineProperty(self, 'status', {value: 0, configurable: true});
              self.onerror && self.onerror(new Event('error'));
              self.onreadystatechange && self.onreadystatechange();
            } catch (e) {}
          }, 30);
          return;
        }
        return origSend.apply(this, arguments);
      };
    })();
    """
    c.send('Page.addScriptToEvaluateOnNewDocument', source=script)


def main():
    c = CDP(port=9555, url_contains='localhost:5173')
    c.send('Page.enable')

    # ---------- 登录 ----------
    c.navigate(f'{BASE}/login', wait=3)
    r = poll(lambda: c.js("return document.querySelectorAll('input').length >= 2"), timeout=20)
    check(bool(r), '0.1 登录页已渲染')

    c.js("""
        const ins = document.querySelectorAll('input');
        const set = (el, v) => {
            el.value = v;
            el.dispatchEvent(new Event('input', {bubbles: true}));
        };
        set(ins[0], 'admin');
        set(ins[1], 'admin' + '123');
        // 按钮文案是「安全登入系统」，不是「登录」——用 /登/ 兼容「登录」「登入」两种写法
        const btn = [...document.querySelectorAll('button')]
            .find(b => /登/.test(b.innerText) && !/忘记|注册/.test(b.innerText));
        if (btn) btn.click();
        return btn ? btn.innerText.trim() : 'NO_BUTTON';
    """)
    ok = poll(lambda: c.js("return location.pathname.indexOf('/login') === -1"), timeout=30)
    check(bool(ok), '0.2 登录成功并跳出 /login', c.js("return location.pathname"))

    # ---------- 第 1 组：正常加载（此时还没注入拦截） ----------
    c.navigate(f'{BASE}/dashboard', wait=3)
    poll(lambda: c.js("return !!document.querySelector('.hero-stats-row')"), timeout=25)
    time.sleep(3)  # 等 fetchData 全部返回

    banner = c.js("return !!document.querySelector('.dashboard-load-error')")
    # 必须先确认总览页真的渲染出来了，否则"没有横幅"可能只是因为整页都没加载
    rendered = c.js("return !!document.querySelector('.hero-stats-row')")
    check(bool(rendered), '1.0 前置：总览页已渲染（否则 1.1 会假通过）', str(rendered))
    check(bool(rendered) and not banner, '1.1 正常加载时无失败横幅（不制造假警报）',
          f'rendered={rendered} banner={banner}')

    cards = c.js("""
        return [...document.querySelectorAll('.hero-card .stat-value')]
            .map(e => e.innerText.trim());
    """)
    check(bool(cards) and len(cards) == 4, '1.2 四张统计卡都渲染', str(cards))
    # 资产总数接口实测 36；断言非 0 证明首屏真取到了数，不是被 0 兜住
    check(bool(cards) and cards[0] not in ('0', ''), '1.3 资产总数非 0（数据真取到了）',
          str(cards[:1] if cards else []))

    # ---------- 第 2 组：注入拦截并打标记，重新加载 ----------
    inject_breaker(c)
    c.js("sessionStorage.setItem('__xdr_fail_stats__', '1')")
    c.navigate(f'{BASE}/dashboard', wait=3)

    got = poll(lambda: c.js("return !!document.querySelector('.dashboard-load-error')"),
               timeout=30)
    check(bool(got), '2.1 取数失败时出现常驻横幅（不再静默）')

    text = c.js("""
        const el = document.querySelector('.dashboard-load-error');
        return el ? el.innerText.replace(/\\s+/g, ' ').trim() : '';
    """)
    check('资产统计' in str(text), '2.2 横幅点名失败的数据块（资产统计）', str(text)[:100])
    check('告警统计' in str(text), '2.3 告警统计也被点名（多处失败都列出）', str(text)[:100])

    # 卡片此时应为 0（因为请求真的失败了）——但页面上必须有横幅说明原因，
    # 不能像以前那样让 0 独自留在那里冒充"确实没有资产"
    cards_fail = c.js("""
        return [...document.querySelectorAll('.hero-card .stat-value')]
            .map(e => e.innerText.trim());
    """)
    check(bool(cards_fail) and cards_fail[0] == '0',
          '2.4 失败时卡片确实归零（说明拦截真的生效了）', str(cards_fail[:2]))

    # ---------- 第 3 组：不许重复提示 ----------
    toast_cards = c.js("return document.querySelectorAll('.toast-card').length")
    # 必须先证明页面真的在总览页、且横幅存在，否则下面这条一起失败时就毫无意义
    on_page = c.js("return !!document.querySelector('.hero-stats-row')")
    check(bool(on_page), '3.0 前置：确实停在总览页（否则后续断言无意义）', str(on_page))

    # 判据不是"toast 数小于某个数"——那是拍脑袋的阈值。
    # 真正要防的退化是：页面在自己 catch 里**又**弹一条"数据加载失败"，
    # 于是 3 个失败接口变成 3 条拦截器提示 + 1 条汇总提示。
    # 所以判据是「toast 里不许出现汇总文案」，条数本身用"最多一条一请求"作上界。
    toast_texts = c.js("""
        return [...document.querySelectorAll('.toast-card')]
            .map(e => e.innerText.replace(/\\s+/g, ' ').trim());
    """)
    joined = ' '.join(toast_texts or [])
    check('以下数据' not in joined,
          '3.1 页面自身不再弹汇总 toast（避免与拦截器重复）', str(joined)[:100])
    # 拦截器对每个失败请求各弹一条，3 个失败最多 3 条；超过说明有别处也在弹
    check(bool(on_page) and int(toast_cards or 0) <= 3,
          '3.2 toast 条数不超过失败请求数（无额外重复）', f'toast={toast_cards}')

    # ---------- 第 4 组：恢复 ----------
    c.js("sessionStorage.removeItem('__xdr_fail_stats__')")
    r = c.js("""
        const btn = [...document.querySelectorAll('.dashboard-load-error button')]
            .find(b => /重试/.test(b.innerText));
        if (btn) { btn.click(); return 'clicked'; }
        return 'no-button';
    """)
    check(r == 'clicked', '4.0 横幅上的重试按钮存在且可点', str(r))

    cleared = poll(lambda: c.js("return !document.querySelector('.dashboard-load-error')"),
                  timeout=30)
    check(bool(cleared), '4.1 点重试成功后横幅自动消失（不永久挂着）', str(r))

    cards_ok = c.js("""
        return [...document.querySelectorAll('.hero-card .stat-value')]
            .map(e => e.innerText.trim());
    """)
    check(bool(cards_ok) and cards_ok[0] not in ('0', ''),
          '4.2 恢复后数值重新取到（不是卡在 0）', str(cards_ok[:1] if cards_ok else []))

    print()
    print(f'合计 PASS={PASS} FAIL={FAIL}')
    return 0 if FAIL == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
