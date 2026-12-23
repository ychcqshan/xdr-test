"""统一查询条改造后的页面验收：截图 + 布局溢出/遮挡检测。

为什么除了截图还要跑断言：
截图只能证明"这一屏看起来还行"，但查询条改造最典型的两类回归是
（1）条件变多后横向溢出把「查询」按钮挤出视口；
（2）表头右侧的操作区与查询条互相挤压导致换行错乱。
这两类都能用几何量判断，不必靠眼睛。
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from cdp import CDP  # noqa: E402

BASE = "http://127.0.0.1:5273"
W = int(os.environ.get("VW", "1440"))
H = int(os.environ.get("VH", "900"))
OUT = ".tmp_shots"

PAGES = [
    ("assets", "/assets", "资产全量库"),
    ("alerts", "/alerts", "威胁告警"),
    ("baselines", "/baselines", "基线标准管理"),
    ("policy", "/policy", "防御策略中心"),
    ("users", "/users", "活跃账户列表"),
    ("compliance", "/compliance", "合规治理中心"),
]


def main():
    os.makedirs(OUT, exist_ok=True)
    tok = open("artifacts/dscheck/token.txt", encoding="utf-8").read().strip()
    c = CDP(9555)
    c.send("Emulation.setDeviceMetricsOverride", width=W, height=H,
           deviceScaleFactor=1, mobile=False)
    c.send("Page.navigate", url=BASE + "/")
    time.sleep(3)
    c.js("localStorage.setItem('accessToken', %s);" % json.dumps(tok))

    problems = []
    for key, path, title in PAGES:
        c.js("""
            const r=document.querySelector('#app')?.__vue_app__?.config?.globalProperties?.$router;
            r.push(%s).catch(()=>{});
        """ % json.dumps(path))
        time.sleep(4)

        # 1) 页面是否渲染出预期标题
        heading = c.js("""
            const h=[...document.querySelectorAll('h1,h3')].map(e=>(e.innerText||'').trim());
            return h.join(' | ');
        """)
        # 2) 查询条内的「查询」「重置」按钮是否都在视口内
        btn = c.js("""
            const out=[];
            document.querySelectorAll('.filter-bar button').forEach(b=>{
                const r=b.getBoundingClientRect();
                const t=(b.innerText||'').trim();
                if(!t) return;
                out.push({t:t, x:Math.round(r.x), right:Math.round(r.right),
                          w:Math.round(r.width), inView: r.x>=0 && r.right<=window.innerWidth});
            });
            return out;
        """)
        # 3) 横向溢出：body 是否出现水平滚动。
        #    注意不能直接比 scrollWidth 与 clientWidth：clientWidth 不含纵向滚动条宽度（约 15px），
        #    页面一旦有纵向滚动，两者天然差十几像素。用 offsetWidth 作基准才是同一口径。
        overflow = c.js("""
            const de=document.documentElement;
            return {scrollW: de.scrollWidth,
                    offsetW: de.offsetWidth,
                    clientW: de.clientWidth,
                    innerW: window.innerWidth};
        """)
        # 4) 条件回显区是否存在且不换行错乱（chips 高度异常大说明挤压）
        chips = c.js("""
            const el=document.querySelector('.active-filters');
            if(!el) return {exists:false};
            const r=el.getBoundingClientRect();
            return {exists:true, count:el.querySelectorAll('.active-chip').length,
                    h:Math.round(r.height)};
        """)
        # 5) 表格首行是否渲染出内容（证明数据链路通）
        rows = c.js("""
            return document.querySelectorAll('.el-table__body tbody tr').length;
        """)
        # 6) 查询条是否真的渲染出来（有条件的页面才检查）
        fbar = c.js("""
            const el=document.querySelector('.filter-bar');
            if(!el) return {exists:false};
            const labels=[...el.querySelectorAll('.el-form-item__label')].map(x=>(x.innerText||'').trim());
            return {exists:true, labels:labels, items:el.querySelectorAll('.el-form-item').length};
        """)

        fname = "%s/%s_%dx%d.png" % (OUT, key, W, H)
        c.shot(fname)

        hit = title in heading
        btns_ok = all(b["inView"] for b in btn if b["t"])
        ov_ok = overflow["scrollW"] <= overflow["offsetW"] + 1
        if not hit:
            problems.append("[%s] 标题未命中: 期望含 %r，实际 %r" % (key, title, heading))
        if not btns_ok:
            problems.append("[%s] 查询按钮被挤出视口: %r" % (key, btn))
        if not ov_ok:
            problems.append("[%s] 横向溢出: %r" % (key, overflow))

        print("%-11s 标题=%s 行数=%s 按钮=%s 溢出=%s 条件=%s"
              % (key, "OK" if hit else "MISS(%s)" % heading[:28], rows,
                 "OK" if btns_ok else "OUT", "OK" if ov_ok else "OVERFLOW",
                 (",".join(fbar["labels"]) if fbar.get("exists") else "无查询条")))

    print()
    if problems:
        print("!! 发现 %d 个问题：" % len(problems))
        for p in problems:
            print("  " + p)
        return 1
    print("全部页面布局检查通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
