"""在标准桌面视口下截图详情页，确认竖排文字是否为窄视口导致。"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from cdp import CDP  # noqa: E402

BASE = "http://127.0.0.1:5273"
AGENT = "AGENT-D9A3D014976A4F35"
AID = "02928963d5618a7f66084f28821f78f9"
W = int(os.environ.get("VW", "1440"))
H = int(os.environ.get("VH", "900"))


def main():
    tok = open("artifacts/dscheck/token.txt", encoding="utf-8").read().strip()
    c = CDP(9555)
    c.send("Emulation.setDeviceMetricsOverride", width=W, height=H,
           deviceScaleFactor=1, mobile=False)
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
    c.shot(".tmp_shots/detail_%dx%d_usb.png" % (W, H))
    print("viewport %dx%d, innerWidth=%s" % (W, H, c.js("return window.innerWidth;")))

    # 检测文字是否被压缩成竖排：元素宽度过窄且高度异常大
    print(c.js("""
        const out=[];
        document.querySelectorAll('.page-title, .card-title, h2, h3, .stat-label').forEach(e=>{
            const r=e.getBoundingClientRect();
            if(r.width>0 && r.height > r.width*2.2 && (e.innerText||'').trim().length>2){
                out.push({cls:e.className, txt:(e.innerText||'').trim().slice(0,20),
                          w:Math.round(r.width), h:Math.round(r.height)});
            }
        });
        return out;
    """))
    return 0


if __name__ == "__main__":
    sys.exit(main())
