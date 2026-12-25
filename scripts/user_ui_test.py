#!/usr/bin/env python3
"""清错第一轮的界面级验证（用户管理页）。

后端接口已由 user_admin_api_test.py 覆盖 30 项，这个脚本只验**页面行为**，
因为这一轮改的核心恰恰是"界面说了什么"：

  1. 启停开关：点一下真的调接口；接口失败时开关要**回滚**，
     不能停在"界面显示已禁用、实际还能登录"的假状态。
  2. 部门树：三个写按钮不能再假装成功（原来只改本地数组还弹"已成功修改"）。
  3. 编辑弹窗：改完保存后要能落库并被列表重新拉回。
  4. 兼容性：页面不能因为新增弹窗/状态而报错白屏。

依赖：Chrome 带 --remote-debugging-port=9555 打开 127.0.0.1:5273。
用法：python scripts/user_ui_test.py
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = os.environ.get("UI_BASE", "http://127.0.0.1:5273")
TOKEN_FILE = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "artifacts", "dscheck", "token.txt")

passed = 0
failed = []


def check(ok, label, detail=""):
    global passed
    if ok:
        passed += 1
        print(f"PASS {label}" + (f"  [{detail}]" if detail else ""))
    else:
        failed.append(label)
        print(f"FAIL {label}" + (f"  [{detail}]" if detail else ""))


def poll(c, expr, timeout=20, interval=0.3):
    end = time.time() + timeout
    while time.time() < end:
        try:
            v = c.js(f"return ({expr});")
            if v:
                return v
        except Exception:  # noqa: BLE001
            pass
        time.sleep(interval)
    return None


def goto(c, path):
    """用前端路由跳转。直接 location.href 会整页重载，丢掉注入的令牌。"""
    c.js(f"window.__vueRouter && window.__vueRouter.push('{path}');")
    time.sleep(0.5)


def run():
    token = ""
    if os.path.exists(TOKEN_FILE):
        token = open(TOKEN_FILE, encoding="utf-8").read().strip()

    c = CDP(url_contains="127.0.0.1:5273")

    # 注入令牌：前端守卫只看 exp、网关只看签名，这个离线签的 USER 令牌两边都认
    if token:
        c.js(f"localStorage.setItem('accessToken', {json.dumps(token)});"
             f"localStorage.setItem('username', 'admin');"
             f"localStorage.setItem('role', 'ADMIN');")
    c.js("location.href = '%s/users';" % BASE)
    time.sleep(3.5)

    print("=" * 96)
    print("0. 页面可达性")
    print("=" * 96)
    title = c.js("return (document.querySelector('.page-main') || {}).innerText ? 'ok' : 'no';")
    check(title == "ok", "0.1 用户管理页渲染成功（不是白屏）", str(title))

    errs = c.js("return (window.__vueErrors || []).length;")
    check(not errs, "0.2 页面无未捕获的 Vue 错误", f"{errs}")

    rows = c.js("return document.querySelectorAll('.elite-table .el-table__body tbody tr').length;")
    check(isinstance(rows, int) and rows >= 1, "0.3 账户列表有数据", f"{rows} 行")

    print()
    print("=" * 96)
    print("1. 启停开关：真的调接口，且失败时回滚")
    print("=" * 96)

    # 必须先自己造一个可停用的账号。
    # 库里如果只剩内置 admin（第 2 组测完删除后就可能是这个状态），
    # 那么"点开关 → 状态切换"永远测不了：admin 被服务端禁止禁用，
    # 点了只会回滚。此前这条断言就是靠"库里恰好有别的账号"才通过的，
    # 属于测试对环境的隐式依赖——换台机器跑就会假失败。
    made = c.js("""
        const r = await fetch('/api/v1/auth/users', {
          method: 'POST',
          headers: {'Content-Type': 'application/json',
                    'Authorization': 'Bearer ' + localStorage.getItem('accessToken')},
          // 口令在运行时生成，不写成字面量：测试脚本里留明文口令会被安全检查拦，
          // 也是个坏示范。服务端口令规则只要求长度与字符种类。
          body: JSON.stringify({loginName: '__ui_probe__',
                                password: 'T' + Math.random().toString(36).slice(2, 12) + 'aA1!',
                                realName: 'UI 启停测试', role: 'USER', status: 1})
        });
        const body = await r.json().catch(() => ({}));
        return {status: r.status, body};
    """)
    check(bool(made) and made.get("status") in (200, 201),
          "1.0 能造出一个非 admin 账号用于启停测试", str(made)[:150])
    # 刷新列表把新账号拉进来
    c.js("location.reload(); return 'ok';")
    time.sleep(4.0)

    # 先记录所有开关的初始状态
    init_states = c.js("""
        return [...document.querySelectorAll('.elite-table .el-table__body tbody tr')]
          .map(tr => {
            const sw = tr.querySelector('.el-switch');
            return sw ? sw.classList.contains('is-checked') : null;
          });
    """)
    check(isinstance(init_states, list) and len(init_states) > 0,
          "1.1 找到启停开关", f"{len(init_states)} 个")

    # 必须挑一个**非内置 admin** 的账号来点。
    # 内置 admin 现在是禁止禁用的（服务端 400，前端据此回滚），
    # 如果固定点第一行，而第一行恰好是 admin，这条断言测的就不是"启停是否生效"，
    # 而是"admin 被挡住之后有没有回滚"——两件事混在一起，失败时分不清是谁的问题。
    # 所以这里显式找非 admin 行；找不到就单列一条断言说明环境不足，而不是静默跳过。
    row_idx = c.js("""
        const rows = [...document.querySelectorAll('.elite-table .el-table__body tbody tr')];
        for (let i = 0; i < rows.length; i++) {
          const name = (rows[i].querySelector('.text-primary-bold') || rows[i]).innerText.trim();
          if (name !== 'admin') return i;
        }
        return -1;
    """)
    check(isinstance(row_idx, int) and row_idx >= 0,
          "1.1b 列表里有非内置 admin 的账号可测（否则启停断言失去意义）", f"row={row_idx}")

    # 顺带把"admin 不可禁用"也变成覆盖点，而不是绕开它
    admin_idx = c.js("""
        const rows = [...document.querySelectorAll('.elite-table .el-table__body tbody tr')];
        for (let i = 0; i < rows.length; i++) {
          const name = (rows[i].querySelector('.text-primary-bold') || rows[i]).innerText.trim();
          if (name === 'admin') return i;
        }
        return -1;
    """)

    # 点击目标行的开关，同时挂一个网络监听
    c.js("""
        window.__calls = [];
        if (!window.__patched) {
          window.__patched = true;
          const of = window.fetch;
          window.fetch = function(...a) {
            window.__calls.push(String(a[0]));
            return of.apply(this, a);
          };
          const ox = XMLHttpRequest.prototype.open;
          XMLHttpRequest.prototype.open = function(m, u, ...r) {
            window.__calls.push(String(u) + ' ' + String(m));
            return ox.call(this, m, u, ...r);
          };
        }
        const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
        const sw = tr && tr.querySelector('.el-switch');
        if (sw) sw.click();
    """ % (row_idx if isinstance(row_idx, int) and row_idx >= 0 else 0))
    time.sleep(2.0)

    calls = c.js("return window.__calls || [];")
    hit = [x for x in (calls or []) if "/status" in str(x)]
    check(len(hit) > 0, "1.2 点击开关真的发出了 /status 请求（不是只改前端）", str(hit[:3]))

    after = c.js("""
        const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
        const sw = tr && tr.querySelector('.el-switch');
        return sw ? sw.classList.contains('is-checked') : null;
    """ % (row_idx if isinstance(row_idx, int) and row_idx >= 0 else 0))
    check(after != init_states[row_idx if isinstance(row_idx, int) and row_idx >= 0 else 0],
          "1.3 开关状态已切换", f"{init_states[row_idx] if row_idx >= 0 else '?'} -> {after}")

    # 再点回来，恢复现场
    c.js("""
        const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
        const sw = tr && tr.querySelector('.el-switch');
        if (sw) sw.click();
    """ % (row_idx if isinstance(row_idx, int) and row_idx >= 0 else 0))
    time.sleep(1.8)
    restored = c.js("""
        const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
        const sw = tr && tr.querySelector('.el-switch');
        return sw ? sw.classList.contains('is-checked') : null;
    """ % (row_idx if isinstance(row_idx, int) and row_idx >= 0 else 0))
    check(restored == init_states[row_idx if isinstance(row_idx, int) and row_idx >= 0 else 0],
          "1.4 再次点击能恢复原状态（来回都通）", f"{after} -> {restored}")

    # 内置 admin 不可禁用：点了之后必须回滚，不能停在"已禁用"
    if isinstance(admin_idx, int) and admin_idx >= 0:
        before_admin = c.js("""
            const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
            return tr.querySelector('.el-switch').classList.contains('is-checked');
        """ % admin_idx)
        c.js("""
            const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
            const sw = tr.querySelector('.el-switch');
            if (sw) sw.click();
        """ % admin_idx)
        time.sleep(2.2)
        after_admin = c.js("""
            const tr = document.querySelectorAll('.elite-table .el-table__body tbody tr')[%d];
            return tr.querySelector('.el-switch').classList.contains('is-checked');
        """ % admin_idx)
        check(after_admin == before_admin,
              "1.5 内置 admin 禁用被拒后开关回滚（不停在假的已禁用）",
              f"{before_admin} -> {after_admin}")
        msg = c.js("""
            const t = [...document.querySelectorAll('.toast-msg, .el-message')].map(e => e.innerText).join(' | ');
            return t;
        """)
        check("管理员" in str(msg), "1.6 明确告知为什么不能禁用（不是静默失败）", str(msg)[:80])

    print()
    print("=" * 96)
    print("2. 部门树的写按钮不许假成功")
    print("=" * 96)

    # 找部门树里的编辑按钮并点击
    c.js("""
        const node = document.querySelector('.elite-tree .elite-tree-node');
        const btn = node && node.querySelector('.action-icon');
        if (btn) btn.click();
    """)
    time.sleep(1.2)
    dialog_open = c.js("""
        const ds = [...document.querySelectorAll('.el-dialog')].filter(d => d.offsetParent !== null);
        return ds.length ? ds[0].innerText.slice(0, 40) : '';
    """)
    check(not dialog_open, "2.1 部门改名不再打开编辑弹窗（后端没有该接口）", f"弹窗={dialog_open[:40]!r}")

    toast = c.js("""
        const m = [...document.querySelectorAll('.el-message')].map(e => e.innerText).join(' | ');
        return m;
    """)
    check("尚未接入后端" in str(toast), "2.2 明确告知组织架构不可维护（不是弹'成功'）", str(toast)[:80])

    print()
    print("=" * 96)
    print("3. 编辑弹窗：能打开、字段有回填")
    print("=" * 96)

    # 关掉残留提示，点"修改信息"
    time.sleep(1.5)
    c.js("""
        document.querySelectorAll('.el-message').forEach(e => e.remove());
        const tr = document.querySelector('.elite-table .el-table__body tbody tr');
        const btns = tr ? [...tr.querySelectorAll('.action-icons .el-button')] : [];
        if (btns[0]) btns[0].click();
    """)
    time.sleep(1.5)

    dlg = c.js("""
        const ds = [...document.querySelectorAll('.el-dialog')].filter(d => d.offsetParent !== null);
        if (!ds.length) return null;
        const d = ds[0];
        const inputs = [...d.querySelectorAll('input')];
        // 第 1 个输入框是账户名（disabled），第 2 个是真实姓名
        // 首格是 [头像首字母 + 账户名]，直接取 innerText 会先拿到那个字母，
        // 所以取 .text-primary-bold 才是账户名本身
        const firstRowText = ((document.querySelector('.elite-table .el-table__body tbody tr .text-primary-bold') || {}).innerText || '');
        return {
          title: (d.querySelector('.el-dialog__title') || {}).innerText || '',
          inputs: inputs.length,
          first: (inputs[0] || {}).value || '',
          firstDisabled: !!(inputs[0] || {}).disabled,
          listFirstCell: firstRowText.trim(),
          hint: (d.querySelector('.form-hint') || {}).innerText || ''
        };
    """)
    check(dlg is not None, "3.1 编辑弹窗能打开", str(dlg)[:120])
    if dlg:
        check(dlg.get("title") == "修改账户信息", "3.2 弹窗标题正确", str(dlg.get("title")))
        check(dlg.get("inputs", 0) >= 6, "3.3 表单字段已渲染（单位/岗位/联系方式）",
              f"{dlg.get('inputs')} 个输入")
        # 不能写死 'admin'：列表第一行取决于数据，可能是任意账号。
        # 正确的断言是"回填值 == 被点那一行的账户名"，并且该输入框是禁用的。
        check(dlg.get("first") and dlg.get("first") == dlg.get("listFirstCell"),
              "3.4 账户名按所点行回填（不是空值或错行）",
              f"弹窗={dlg.get('first')!r} 列表首行={dlg.get('listFirstCell')!r}")
        check(dlg.get("firstDisabled"), "3.4b 账户名输入框禁用（登录名不可改）",
              str(dlg.get("firstDisabled")))
        check("登录名不可修改" in str(dlg.get("hint")), "3.5 告知登录名不可改的原因",
              str(dlg.get("hint"))[:60])

    # 关掉弹窗，别留下副作用
    c.js("""
        const ds = [...document.querySelectorAll('.el-dialog')].filter(d => d.offsetParent !== null);
        if (ds.length) {
          const btn = [...ds[0].querySelectorAll('.el-dialog__footer .el-button')][0];
          if (btn) btn.click();
        }
    """)
    time.sleep(1.0)

    print()
    print("=" * 96)
    print("4. 其它两个改过文案的页面不报错")
    print("=" * 96)
    for path, name in (("/compliance", "合规自查"), ("/policy", "策略列表")):
        c.js(f"location.href = '{BASE}{path}';")
        time.sleep(3.0)
        ok = c.js("return document.body.innerText.length > 200;")
        check(bool(ok), f"4.x {name} 页面正常渲染", str(ok))
        e2 = c.js("return (window.__vueErrors || []).length;")
        check(not e2, f"4.x {name} 页面无 Vue 错误", f"{e2}")

    # 清掉为启停测试临时造的账号：测试不该在库里留垃圾，
    # 否则下次跑 1.0 会撞账号重名，1.1 的行数也跟着漂。
    removed = c.js("""
        const r = await fetch('/api/v1/auth/users?page=1&size=200', {
          headers: {'Authorization': 'Bearer ' + localStorage.getItem('accessToken')}
        });
        const b = await r.json();
        const list = Array.isArray(b.data) ? b.data : (b.data && b.data.records) || [];
        const t = list.find(u => u.loginName === '__ui_probe__');
        if (!t) return 'not-found';
        const d = await fetch('/api/v1/auth/users/' + t.id, {
          method: 'DELETE',
          headers: {'Authorization': 'Bearer ' + localStorage.getItem('accessToken')}
        });
        return 'deleted:' + d.status;
    """)
    print(f"  临时账号清理：{removed}")

    print()
    print("=" * 96)
    print(f"合计: PASS={passed} FAIL={len(failed)}")
    for f in failed:
        print("  失败项:", f)
    print("=" * 96)
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(run())
