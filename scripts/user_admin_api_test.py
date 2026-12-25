#!/usr/bin/env python3
"""用户管理接口（启停/编辑/删除）的权限与安全边界验证。

为什么必须单独立这个脚本：
这一轮补的三个写接口（S-AUTH-008/009/010）能**删掉管理员**。
而网关按设计只做身份透传、不做角色鉴权（全仓仅 insight 的 LLM 配置接口
自己判了 ADMIN），所以「服务侧有没有判角色」只能靠实测确认。

脚本覆盖四组：
  1. 无角色头 / 非 ADMIN 角色 → 403（含 POST 创建，它原来也是裸的）
  2. ADMIN → 能启停、能改资料、能删除，且改动真的落库
  3. 保护规则：内置 admin 不允许禁用/删除（否则整个系统再也登不进去）
  4. 禁用后登录查询带 status=1 → 该账号登不进来（这是「禁用」唯一有意义的验收点）

直连 8001，自己扮演网关注入 X-User-* 头。
"""

import json
import sys
import urllib.error
import urllib.request
import uuid

# 本机有 HTTP_PROXY，urllib 不认 NO_PROXY 里的 127.0.0.1（curl 通、python 报 0）
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

BASE = "http://127.0.0.1:8001"

ADMIN_HDR = {"X-User-Id": "U-TEST-ADMIN", "X-User-Name": "test-admin", "X-User-Role": "ADMIN"}
USER_HDR = {"X-User-Id": "U-TEST-USER", "X-User-Name": "test-user", "X-User-Role": "OPERATOR"}
ANON_HDR = {}  # 模拟直连端口、没有网关注入角色的情形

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


def call(method, path, body=None, headers=None, timeout=15):
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with _OPENER.open(req, timeout=timeout) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return 0, str(e)


def body_of(raw):
    try:
        return json.loads(raw)
    except Exception:  # noqa: BLE001
        return None


def list_users():
    st, raw = call("GET", "/api/v1/auth/users", headers=ADMIN_HDR)
    b = body_of(raw)
    if st != 200 or not b:
        return []
    return b.get("data") or []


def create_probe_user(login_name, password="Probe@12345"):
    """建一个一次性测试账号。返回 id，失败返回 None。"""
    st, raw = call("POST", "/api/v1/auth/users", {
        "loginName": login_name,
        "password": password,
        "realName": "接口验证账号",
        "role": "OPERATOR",
        "unitLevel1": "某省厅",
        "department": "验证部",
    }, headers=ADMIN_HDR)
    if st != 200:
        return None, raw
    for u in list_users():
        if u.get("loginName") == login_name:
            return u.get("id"), raw
    return None, raw


def main():
    print("=" * 96)
    print("0. 服务可用性")
    print("=" * 96)
    st, raw = call("GET", "/api/v1/auth/users", headers=ADMIN_HDR)
    check(st == 200, "0.1 用户列表可读", f"status={st}")
    users = list_users()
    check(len(users) > 0, "0.2 列表非空（否则后面的 id 断言无从谈起）", f"{len(users)} 条")
    has_admin = any((u.get("loginName") or "").lower() == "admin" for u in users)
    print(f"     内置 admin 账号存在: {has_admin}")

    print()
    print("=" * 96)
    print("1. 权限：非 ADMIN 必须被拒（这一组是本次新增接口的主要风险）")
    print("=" * 96)

    for label, hdr in (("无角色头（模拟直连端口）", ANON_HDR), ("OPERATOR 角色", USER_HDR)):
        st, raw = call("POST", "/api/v1/auth/users", {
            "loginName": "should-not-exist", "password": "x", "role": "ADMIN"
        }, headers=hdr)
        check(st == 403, f"1.1 创建用户被拒 - {label}", f"status={st}")

        st, raw = call("PUT", "/api/v1/auth/users/whatever/status?status=0", headers=hdr)
        check(st == 403, f"1.2 启停用户被拒 - {label}", f"status={st}")

        st, raw = call("DELETE", "/api/v1/auth/users/whatever", headers=hdr)
        check(st == 403, f"1.3 删除用户被拒 - {label}", f"status={st}")

        st, raw = call("PUT", "/api/v1/auth/users/whatever", {"realName": "hack"}, headers=hdr)
        check(st == 403, f"1.4 改用户资料被拒 - {label}", f"status={st}")

    print()
    print("=" * 96)
    print("2. ADMIN 正常路径：建 → 改 → 启停 → 删，且改动真的落库")
    print("=" * 96)

    login = "probe_" + uuid.uuid4().hex[:8]
    uid, raw = create_probe_user(login)
    check(uid is not None, "2.1 ADMIN 能创建账号", raw[:120])
    if not uid:
        check(False, "2.2 后续断言被跳过：没拿到测试账号 id")
        summarize()
        return 1

    # 2.3 改资料
    st, raw = call("PUT", f"/api/v1/auth/users/{uid}", {
        "realName": "改名后的姓名",
        "role": "AUDITOR",
        "department": "审计部",
        "post": "审计员",
        "phone": "13800000000",
        "email": "probe@example.com",
        "unitLevel1": "某省厅",
        "unitLevel2": "某市局",
    }, headers=ADMIN_HDR)
    check(st == 200, "2.2 修改资料返回 200", f"status={st} raw={raw[:100]}")

    row = next((u for u in list_users() if u.get("id") == uid), None)
    check(row is not None and row.get("realName") == "改名后的姓名",
          "2.3 姓名已真实落库（不是只改前端）", str((row or {}).get("realName")))
    check(row is not None and row.get("role") == "AUDITOR", "2.4 角色已更新", str((row or {}).get("role")))
    check(row is not None and row.get("unitLevel2") == "某市局",
          "2.5 二级单位已更新", str((row or {}).get("unitLevel2")))
    check(row is not None and not row.get("password"),
          "2.6 列表不回传口令哈希", str((row or {}).get("password")))

    # 2.7 禁用
    st, raw = call("PUT", f"/api/v1/auth/users/{uid}/status?status=0", headers=ADMIN_HDR)
    check(st == 200, "2.7 禁用返回 200", f"status={st} raw={raw[:100]}")
    row = next((u for u in list_users() if u.get("id") == uid), None)
    check(row is not None and row.get("status") == 0, "2.8 状态已落库为 0",
          str((row or {}).get("status")))

    # 2.9 禁用后登录必须失败——这是"禁用"唯一有意义的验收点
    st, raw = call("POST", "/api/v1/auth/login", {"username": login, "password": "Probe@12345"})
    b = body_of(raw)
    check(st != 200 or (b or {}).get("code") != 200,
          "2.9 被禁用的账号无法登录（否则禁用只是改了个字段）",
          f"status={st} code={(b or {}).get('code')}")

    # 2.10 启用后能登录（反向证明 2.9 不是"这个账号本来就登不进"）
    st, raw = call("PUT", f"/api/v1/auth/users/{uid}/status?status=1", headers=ADMIN_HDR)
    check(st == 200, "2.10 重新启用返回 200", f"status={st}")
    st, raw = call("POST", "/api/v1/auth/login", {"username": login, "password": "Probe@12345"})
    b = body_of(raw)
    check((b or {}).get("code") == 200, "2.11 启用后可以正常登录（证明 2.9 有效）",
          f"code={(b or {}).get('code')}")

    # 2.12 删除
    st, raw = call("DELETE", f"/api/v1/auth/users/{uid}", headers=ADMIN_HDR)
    check(st == 200, "2.12 删除返回 200", f"status={st} raw={raw[:100]}")
    row = next((u for u in list_users() if u.get("id") == uid), None)
    check(row is None, "2.13 删除后列表里查不到（逻辑删除已生效）", str(row))
    st, raw = call("POST", "/api/v1/auth/login", {"username": login, "password": "Probe@12345"})
    b = body_of(raw)
    check((b or {}).get("code") != 200, "2.14 删除后无法登录", f"code={(b or {}).get('code')}")

    # 2.15 删除不存在的 id
    st, raw = call("DELETE", "/api/v1/auth/users/NOT-EXIST", headers=ADMIN_HDR)
    check(st >= 400, "2.15 删除不存在的用户报错而不是 200", f"status={st}")

    print()
    print("=" * 96)
    print("3. 保护规则：内置 admin 不能被禁用/删除")
    print("=" * 96)

    if has_admin:
        admin_row = next(u for u in list_users() if (u.get("loginName") or "").lower() == "admin")
        aid = admin_row.get("id")
        st, raw = call("PUT", f"/api/v1/auth/users/{aid}/status?status=0", headers=ADMIN_HDR)
        b = body_of(raw)
        check(st >= 400, "3.1 禁用内置 admin 被拒绝（否则整系统再也登不进去）",
              f"status={st} msg={(b or {}).get('message')}")
        st, raw = call("DELETE", f"/api/v1/auth/users/{aid}", headers=ADMIN_HDR)
        b = body_of(raw)
        check(st >= 400, "3.2 删除内置 admin 被拒绝", f"status={st} msg={(b or {}).get('message')}")
        still = next((u for u in list_users() if u.get("id") == aid), None)
        check(still is not None and still.get("status") == 1,
              "3.3 admin 仍是启用状态（前两条拒绝真的生效了）", str((still or {}).get("status")))
    else:
        print("     （本环境没有名为 admin 的账号，跳过 3.1–3.3）")

    print()
    print("=" * 96)
    print("4. 非法入参：不能被静默接受")
    print("=" * 96)

    login2 = "probe_" + uuid.uuid4().hex[:8]
    uid2, _ = create_probe_user(login2)
    if uid2:
        st, raw = call("PUT", f"/api/v1/auth/users/{uid2}/status?status=9", headers=ADMIN_HDR)
        check(st >= 400, "4.1 status=9 被拒绝（不是静默写入）", f"status={st}")
        st, raw = call("PUT", f"/api/v1/auth/users/{uid2}/status", headers=ADMIN_HDR)
        check(st >= 400, "4.2 缺少 status 参数时报错", f"status={st}")
        # 收尾清理
        call("DELETE", f"/api/v1/auth/users/{uid2}", headers=ADMIN_HDR)
    else:
        check(False, "4.x 第二个测试账号没建成功，断言被跳过")

    return summarize()


def summarize():
    print()
    print("=" * 96)
    print(f"合计: PASS={passed} FAIL={len(failed)}")
    for f in failed:
        print("  失败项:", f)
    print("=" * 96)
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
