"""精确验证外设表的搜索过滤（按 tab-pane 作用域取元素）。

上一版用了全局选择器 `.el-table__body tbody tr` 与 `.el-pagination__total`，
但该页面 7 个 tab 的表格都常驻 DOM（Element Plus 的 el-tab-pane 默认不销毁），
全局取到的第一个匹配项是**进程表**（25 行）而不是外设表（36 行），
于是"分页 total 没变化"和"表格没清空"两项被误报为缺陷。

这里改成：先定位到外设那个 el-tab-pane，再在它内部查表与分页器。
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
AGENT_ID = os.environ.get("UI_AGENT", "AGENT-D9A3D014976A4F35")
ASSET_ROW_ID = os.environ.get("UI_ASSET_ID", "02928963d5618a7f66084f28821f78f9")
SHOT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".tmp_shots")

PASS = []
FAIL = []


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    print("  [%s] %s%s" % ("ok" if ok else "FAIL", name, (" -> " + str(detail)) if detail and not ok else ""))


# 在"外设"pane 内执行操作的通用 JS 前缀
SCOPE = """
  const panes=[...document.querySelectorAll('.el-tab-pane')];
  const pane=panes.find(p=>/设备名称|首次插入/.test(p.innerText||''));
  if(!pane) return '__NO_PANE__';
"""


def main():
    token_path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                              "artifacts", "dscheck", "token.txt")
    token = os.environ.get("UI_TOKEN", "")
    if not token and os.path.exists(token_path):
        token = open(token_path, encoding="utf-8").read().strip()
    if not token:
        print("缺少令牌，先跑 scripts/mint_test_token.py")
        return 1

    tabs = json.loads(__import__("urllib.request", fromlist=["urlopen"]).urlopen(
        "http://127.0.0.1:9555/json/list").read().decode())
    page = next((t for t in tabs if t.get("type") == "page"), None)
    if not page:
        print("没有可用的标签页")
        return 1

    c = CDP(9555, ws_url=page["webSocketDebuggerUrl"])
    c.send("Page.navigate", url=BASE + "/")
    time.sleep(3)
    c.js("localStorage.setItem('accessToken', %s);" % json.dumps(token))
    c.js("localStorage.setItem('username','admin');localStorage.setItem('role','ADMIN');")

    c.js("""
        const app=document.querySelector('#app')?.__vue_app__;
        const r=app?.config?.globalProperties?.$router;
        r.push({path:'/assets/%s', query:{agentId:'%s'}}).catch(()=>{});
    """ % (ASSET_ROW_ID, AGENT_ID))
    time.sleep(4)

    # 切到外设 tab
    c.js("""
        const tabs=[...document.querySelectorAll('.el-tabs__item')];
        const t=tabs.find(x=>/外设/.test(x.innerText));
        if(t)t.click();
    """)
    time.sleep(2)

    pane_ok = c.js(SCOPE + "return pane ? 'found' : 'missing';")
    print("外设 pane: %s" % pane_ok)

    # 1. 外设 pane 内的行数与分页 total
    before = c.js(SCOPE + """
        const rows=pane.querySelectorAll('.el-table__body tbody tr').length;
        const tot=pane.querySelector('.el-pagination__total');
        return JSON.stringify({rows:rows, total:tot?tot.innerText.trim():''});
    """)
    print("初始: %s" % before)
    b = json.loads(before) if isinstance(before, str) else before
    check("外设首页有数据行", b["rows"] > 0, b)
    check("分页 total 显示 35 台设备", "35" in b["total"], b)

    # 2. 输入必然不命中的关键词
    c.js(SCOPE + """
        const inp=pane.querySelector('.tab-search-input input');
        if(!inp) return 'no-input';
        const s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
        s.call(inp,'zzz-no-such-device-zzz');
        inp.dispatchEvent(new Event('input',{bubbles:true}));
        return 'ok';
    """)
    time.sleep(1.5)
    after = c.js(SCOPE + """
        const rows=pane.querySelectorAll('.el-table__body tbody tr').length;
        const tot=pane.querySelector('.el-pagination__total');
        return JSON.stringify({rows:rows, total:tot?tot.innerText.trim():''});
    """)
    print("搜索无命中: %s" % after)
    a2 = json.loads(after) if isinstance(after, str) else after
    check("搜索无命中时表格清空", a2["rows"] == 0, a2)
    check("分页 total 随筛选变化", a2["total"] != b["total"], "before=%s after=%s" % (b["total"], a2["total"]))

    # 3. 输入命中关键词（Kingston）
    c.js(SCOPE + """
        const inp=pane.querySelector('.tab-search-input input');
        const s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
        s.call(inp,'kingston');
        inp.dispatchEvent(new Event('input',{bubbles:true}));
    """)
    time.sleep(1.5)
    hit = c.js(SCOPE + """
        const rows=[...pane.querySelectorAll('.el-table__body tbody tr')];
        return JSON.stringify({rows:rows.length, text:rows.map(r=>r.innerText).join(' ').slice(0,200)});
    """)
    print("搜索 kingston: %s" % hit)
    h = json.loads(hit) if isinstance(hit, str) else hit
    check("命中关键词能过滤出结果", 0 < h["rows"] < b["rows"], h)
    check("命中结果内容正确", "kingston" in h["text"].lower(), h["text"][:80])

    # 4. 清空恢复
    c.js(SCOPE + """
        const inp=pane.querySelector('.tab-search-input input');
        const s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
        s.call(inp,'');
        inp.dispatchEvent(new Event('input',{bubbles:true}));
    """)
    time.sleep(1.5)
    rest = c.js(SCOPE + "return pane.querySelectorAll('.el-table__body tbody tr').length;")
    check("清空搜索后数据恢复", rest == b["rows"], "rows=%s expect=%s" % (rest, b["rows"]))

    c.shot(os.path.join(SHOT_DIR, "usb_search_precise.png"))
    print("\n通过 %d 项，失败 %d 项" % (len(PASS), len(FAIL)))
    if FAIL:
        print("失败项: %s" % ", ".join(FAIL))
    return 0 if not FAIL else 1


if __name__ == "__main__":
    sys.exit(main())
