"""滚动截取策略页下半部的「策略清单」区，确认清单与查询条渲染正常。

单独一个脚本是因为整页截图会截在首屏，清单区在折叠线以下看不到。
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from cdp import CDP  # noqa: E402

BASE = "http://127.0.0.1:5273"
OUT = ".tmp_shots"


def main():
    os.makedirs(OUT, exist_ok=True)
    tok = open("artifacts/dscheck/token.txt", encoding="utf-8").read().strip()
    c = CDP(9555)
    c.send("Emulation.setDeviceMetricsOverride", width=1440, height=1000,
           deviceScaleFactor=1, mobile=False)
    c.send("Page.navigate", url=BASE + "/")
    time.sleep(3)
    c.js("localStorage.setItem('accessToken', %s);" % json.dumps(tok))
    c.js("""
        const r=document.querySelector('#app')?.__vue_app__?.config?.globalProperties?.$router;
        r.push('/policy').catch(()=>{});
    """)
    time.sleep(4)

    # 滚到「策略清单」标题
    found = c.js("""
        const h=[...document.querySelectorAll('h3')].find(e=>/策略清单/.test(e.innerText||''));
        if(!h) return {found:false};
        h.scrollIntoView({block:'start'});
        return {found:true, top:Math.round(h.getBoundingClientRect().top)};
    """)
    time.sleep(1)
    c.shot("%s/policy_list_section.png" % OUT)

    # 清单表与查询条的几何量
    info = c.js("""
        const card=[...document.querySelectorAll('.bento-card')].find(
          e=>(e.innerText||'').includes('策略清单'));
        if(!card) return {card:false};
        const rows=card.querySelectorAll('.el-table__body tbody tr').length;
        const fbar=card.querySelector('.filter-bar');
        const labels=fbar?[...fbar.querySelectorAll('.el-form-item__label')].map(x=>(x.innerText||'').trim()):[];
        const heads=[...card.querySelectorAll('.el-table__header th')].map(x=>(x.innerText||'').trim()).filter(Boolean);
        const r=card.getBoundingClientRect();
        return {card:true, rows:rows, labels:labels, headers:heads,
                w:Math.round(r.width), h:Math.round(r.height),
                overflowX: card.scrollWidth > card.clientWidth + 1};
    """)
    print("region found:", found)
    print("card info:", info)
    return 0 if info.get("card") and not info.get("overflowX") else 1


if __name__ == "__main__":
    sys.exit(main())
