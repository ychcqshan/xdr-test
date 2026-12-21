"""探测外设 tab 的 DOM 结构：确认分页器与表格到底挂在哪个 pane 下。"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from cdp import CDP  # noqa: E402

BASE = "http://127.0.0.1:5273"
AGENT = "AGENT-D9A3D014976A4F35"
AID = "02928963d5618a7f66084f28821f78f9"


def main():
    tok = open("artifacts/dscheck/token.txt", encoding="utf-8").read().strip()
    c = CDP(9555)
    c.send("Page.navigate", url=BASE + "/")
    time.sleep(3)
    c.js("localStorage.setItem('accessToken', %s);" % json.dumps(tok))
    c.js("""
        const r=document.querySelector('#app')?.__vue_app__?.config?.globalProperties?.$router;
        r.push({path:'/assets/%s', query:{agentId:'%s'}}).catch(()=>{});
    """ % (AID, AGENT))
    time.sleep(4)
    c.js("""
        const t=[...document.querySelectorAll('.el-tabs__item')].find(x=>/外设/.test(x.innerText));
        if(t)t.click();
    """)
    time.sleep(2)

    print("=== 所有 pane 概览 ===")
    print(c.js("""
        return [...document.querySelectorAll('.el-tab-pane')].map((p,i)=>{
            const head=[...p.querySelectorAll('.el-table__header th .cell')].map(e=>e.innerText.trim()).join(',');
            return {i:i, id:p.id, rows:p.querySelectorAll('.el-table__body tbody tr').length,
                    totals:[...p.querySelectorAll('.el-pagination__total')].map(e=>e.innerText.trim()),
                    inputs:[...p.querySelectorAll('input')].map(e=>e.className+'|'+(e.placeholder||'')),
                    head:head.slice(0,80)};
        });
    """))

    print("\n=== 搜索框数量（全局 tab-search-input）===")
    print(c.js("""
        return [...document.querySelectorAll('.tab-search-input')].map(e=>e.tagName+'.'+e.className+'|'+(e.placeholder||''));
    """))

    print("\n=== 输入不命中关键词后 ===")
    c.js("""
        const inp=document.querySelector('.tab-search-input input, input.tab-search-input');
        const s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
        s.call(inp,'zzz-no-such-device-zzz');
        inp.dispatchEvent(new Event('input',{bubbles:true}));
    """)
    time.sleep(2.5)
    print(c.js("""
        return [...document.querySelectorAll('.el-tab-pane')].map((p,i)=>{
            return {i:i, rows:p.querySelectorAll('.el-table__body tbody tr').length,
                    totals:[...p.querySelectorAll('.el-pagination__total')].map(e=>e.innerText.trim())};
        }).filter(o=>o.rows>0 || o.totals.length);
    """))
    c.shot(".tmp_shots/probe_after_search.png")
    return 0


if __name__ == "__main__":
    sys.exit(main())
