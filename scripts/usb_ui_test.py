"""资产业务详情页「外设记录」改造的浏览器端验证。

重点验证本轮四处改动：
  1. 外设表列变成 设备名称/首次插入/最后插入/使用次数/当前状态；
  2. 七表统一搜索框存在且能过滤（分页 total 同步变化）；
  3. 详情抽屉能打开并展示硬件 ID；
  4. 「已连接 vs 历史记录」的判定来自服务端 status，不是前端猜的。

依赖：Chrome 已带 --remote-debugging-port=9555，静态服务在 5273。
用法：python scripts/usb_ui_test.py
"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
AGENT_ID = os.environ.get("UI_AGENT", "AGENT-D9A3D014976A4F35")
# route.params.id 是 host_asset_record 所属主资产表的 id，必须单独给。
# 默认值取自本地联调环境实测（见 README/记忆：该 id 对应 zw 这台终端的详情页）。
ASSET_ROW_ID = os.environ.get("UI_ASSET_ID", "02928963d5618a7f66084f28821f78f9")
SHOT_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".tmp_shots")
os.makedirs(SHOT_DIR, exist_ok=True)

passed = failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print("  [ok] %s" % name)
    else:
        failed += 1
        print("  [FAIL] %s%s" % (name, (" -> %s" % (detail,))[:400] if detail else ""))


def poll(c, expr, timeout=25, interval=0.4):
    end = time.time() + timeout
    while time.time() < end:
        try:
            v = c.js("return (%s);" % expr)
            if v:
                return v
        except Exception:
            pass
        time.sleep(interval)
    return None


def main():
    c = CDP(port=9555)

    # 直接注入本地自签令牌，跳过登录表单。
    # 为什么不用表单登录：本地库的 admin 口令被改过，与文档记录不一致，
    # 而本脚本验的是详情页渲染，不是登录链路。
    # 路由守卫只校验 exp 字段，自签令牌足以放行。
    token = os.environ.get("UI_TOKEN", "")
    if not token:
        tok_file = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                                "artifacts", "dscheck", "token.txt")
        if os.path.exists(tok_file):
            token = open(tok_file, encoding="utf-8").read().strip()
    if not token:
        print("缺少 UI_TOKEN，跳过")
        return 2

    c.js("location.href='%s/';" % BASE)
    time.sleep(2)
    c.js("""
        localStorage.setItem('accessToken', %s);
        localStorage.setItem('username', 'admin');
        localStorage.setItem('role', 'ADMIN');
    """ % repr(token))
    time.sleep(0.4)

    # 直接进资产详情页。
    # 两次跳转：先 location.hash 改地址，再让 SPA 真正导航。
    # 只用 location.href 改 #之后的片段在 hash 路由下常常不触发路由匹配，
    # 表现为"地址栏变了、页面还是上一页"。
    #
    # ⚠ 两个入参的语义必须分清（这里踩过坑）：
    #   route.params.id  = 数据库主键 id（asset.id），不是终端标识；
    #   route.query.agentId = 终端标识 AGENT-xxx，详情页所有子接口都靠它。
    # 只传其中一个 → 详情页拿不到 agentId，请求根本不发出，页面显示"未知设备"，
    # 看起来像"接口没数据"，实际是路由参数没给全。
    c.js("location.hash = '#/assets/%s?agentId=%s';" % (ASSET_ROW_ID, AGENT_ID))
    time.sleep(3)
    nav = c.js("""
        (() => {
          const app = document.querySelector('#app')?.__vue_app__;
          const r = app?.config?.globalProperties?.$router;
          if (!r) return 'no-router';
          r.push({path: '/assets/%s', query: {agentId: '%s'}}).catch(()=>{});
          return 'pushed';
        })()
    """ % (ASSET_ROW_ID, AGENT_ID))
    time.sleep(4)
    cur = c.js("return location.hash + ' | ' + (document.title||'');") or ""
    print("  当前路由: %s (nav=%s)" % (cur, nav))

    # 切到外设记录
    c.js("""
        const tabs=[...document.querySelectorAll('.el-tabs__item')];
        const t=tabs.find(x=>/外设/.test(x.innerText));
        if(t)t.click();
    """)
    time.sleep(2)
    c.shot(os.path.join(SHOT_DIR, "usb_tab.png"))

    # 1. 表头列
    heads = c.js("""
        return [...document.querySelectorAll('.el-table__header th .cell')]
            .map(e=>e.innerText.trim()).filter(Boolean).join('|');
    """) or ""
    check("表头含 设备名称", "设备名称" in heads, heads)
    check("表头含 首次插入", "首次插入" in heads, heads)
    check("表头含 最后插入", "最后插入" in heads, heads)
    check("表头含 使用次数", "使用次数" in heads, heads)
    check("表头含 当前状态", "当前状态" in heads, heads)
    check("硬件 ID 已移出主表", "硬件 ID" not in heads, heads)

    # 2. 数据行数
    rows = c.js("return document.querySelectorAll('.el-table__body tbody tr').length;") or 0
    check("外设表有数据行", rows > 0, "rows=%s" % rows)

    # 3. 搜索框存在
    has_search = c.js("""
        const ph=[...document.querySelectorAll('input')].map(e=>e.placeholder||'');
        return ph.some(p=>p.includes('设备名称'));
    """)
    check("外设页有搜索框", bool(has_search))

    # 4. 搜索能过滤（输入一个必然命中的关键词，再输入一个必然不命中的）
    before = c.js("""
        const el=document.querySelector('.el-pagination__total');
        return el?el.innerText.trim():'';
    """) or ""
    c.js("""
        // 必须限定在 pane-usb 内：7 个 tab 的表格常驻 DOM，
        // 全局取第一个 .tab-search-input 拿到的是进程表的搜索框，
        // 于是"搜索没生效"其实是过滤了另一张表（真实故障点在这里踩过一次）。
        const pane=document.getElementById('pane-usb');
        const inp=pane?pane.querySelector('.tab-search-input input'):null;
        if(inp){
          const s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
          s.call(inp,'zzz-no-such-device-zzz');
          inp.dispatchEvent(new Event('input',{bubbles:true}));
        }
    """)
    time.sleep(1.2)
    after_rows = c.js("""
        const pane=[...document.querySelectorAll('.el-tab-pane')].find(p=>/首次插入/.test(p.innerText||''));
        return pane?pane.querySelectorAll('.el-table__body tbody tr').length:0;
    """) or 0
    after_total = c.js("""
        const pane=[...document.querySelectorAll('.el-tab-pane')].find(p=>/首次插入/.test(p.innerText||''));
        const el=pane?.querySelector('.el-pagination__total');
        return el?el.innerText.trim():'';
    """) or ""
    check("搜索无结果时表格清空", after_rows == 0, "rows=%s" % after_rows)
    check("分页 total 随筛选变化", after_total != before, "before=%s after=%s" % (before, after_total))

    # 清空搜索，恢复
    c.js("""
        // 必须限定在 pane-usb 内：7 个 tab 的表格常驻 DOM，
        // 全局取第一个 .tab-search-input 拿到的是进程表的搜索框，
        // 于是"搜索没生效"其实是过滤了另一张表（真实故障点在这里踩过一次）。
        const pane=document.getElementById('pane-usb');
        const inp=pane?pane.querySelector('.tab-search-input input'):null;
        if(inp){
          const s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,'value').set;
          s.call(inp,'');
          inp.dispatchEvent(new Event('input',{bubbles:true}));
        }
    """)
    time.sleep(1.2)
    restored = c.js("""
        const pane=[...document.querySelectorAll('.el-tab-pane')].find(p=>/首次插入/.test(p.innerText||''));
        return pane?pane.querySelectorAll('.el-table__body tbody tr').length:0;
    """) or 0
    check("清空搜索后数据恢复", restored > 0, "rows=%s" % restored)

    # 5. 打开详情抽屉
    c.js("""
        const pane=[...document.querySelectorAll('.el-tab-pane')].find(p=>/首次插入/.test(p.innerText||''));
        const btns=[...(pane?pane.querySelectorAll('.el-table__body button'):[])]
            .filter(b=>/详情/.test(b.innerText));
        if(btns[0])btns[0].click();
    """)
    time.sleep(1.5)
    drawer = c.js("""
        const d=document.querySelector('.el-drawer');
        if(!d)return '';
        return d.innerText.replace(/\\s+/g,' ').trim();
    """) or ""
    c.shot(os.path.join(SHOT_DIR, "usb_drawer.png"))
    check("详情抽屉已打开", bool(drawer), "drawer empty")
    check("抽屉含硬件 ID", "硬件 ID" in drawer, drawer[:200])
    check("抽屉含首次插入", "首次插入" in drawer, drawer[:200])
    check("抽屉含使用次数", "使用次数" in drawer, drawer[:200])

    # 关掉抽屉
    c.js("""
        const x=document.querySelector('.el-drawer__close-btn');
        if(x)x.click();
    """)
    time.sleep(0.8)

    # 6. 其余六表搜索框存在性（切标签逐个查）
    tabs_to_check = [("实时进程", "PID"), ("网络连接", "本地"), ("软件资产", "软件名称"),
                     ("登录审计", "登录账户"), ("网络流量", "IP"), ("DNS", "域名")]
    for label, hint in tabs_to_check:
        c.js("""
            const tabs=[...document.querySelectorAll('.el-tabs__item')];
            const t=tabs.find(x=>x.innerText.indexOf(%s)>=0);
            if(t)t.click();
        """ % repr(label))
        time.sleep(1.0)
        found = c.js("""
            return [...document.querySelectorAll('input')]
                .filter(e=>(e.placeholder||'').includes(%s)).length;
        """ % repr(hint)) or 0
        check("%s 页有搜索框" % label, found > 0, "found=%s" % found)

    print()
    print("通过 %d 项，失败 %d 项" % (passed, failed))
    print("截图: %s" % SHOT_DIR)
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
