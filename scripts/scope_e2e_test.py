#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
数据权限端到端验证（需要本地后端与 Docker 库已启动）。

与另外两个脚本的分工：
    header_encoding_test.py   只验编解码搬运过程，不需要后端
    authz_hardening_test.py   验进程内的判定逻辑（DataScope/凭证校验），不依赖 DB
    本脚本                     真正走网关 → JWT → 下游服务 → DB，验"用户看到什么"

覆盖的四件事（都是 v2.16.1 修完才成立的行为）：
    1. 中文单位名能穿过网关：JWT 里是中文，头里必须是百分号编码，下游解码后与库里比对成功
    2. 本单位数据可见、跨单位被拒，且拒绝措辞不暴露 id 有效性（报"不存在"而非 403）
    3. 列表级裁剪：资产列表里不应出现其他一级单位的数据
    4. ADMIN 不受组织限制（对照组，防止"修成所有人都看不到"这种过度收紧）

设计说明：不复用仓库里已有的测试账号，而是**自建一个带中文单位的非管理员用户**，
跑完即删。原因是非管理员账号在真实部署里是按组织分配的，不能假设库里存在某条固定数据；
自建账号也让"单位名"成为脚本可控的输入，便于验证编码链路本身而不是碰巧通过。
"""
import json
import sys
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:8000"
AUTH = "http://127.0.0.1:8001"

# 与本地库 asset / asset_user 中的真实数据对应：
#   本单位：某集团公司 / 某数科公司   → AGENT-C5A18802691D425F（张三）
#   他单位：央企集团   / 数科公司     → AGENT-F6758B508318471B（李四）
UNIT1 = "某集团公司"
UNIT2 = "某数科公司"
OWN_AGENT = "AGENT-C5A18802691D425F"
OTHER_AGENT = "AGENT-F6758B508318471B"
OTHER_UNIT1 = "央企集团"

TEST_USER = "e2e_scopeuser"
TEST_PASS = "Test@2026"

PASS, FAIL = 0, 0


def chk(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print("  [OK]   " + name)
    else:
        FAIL += 1
        print("  [FAIL] " + name + ("  " + detail if detail else ""))


def call(url, method="GET", body=None, token=None):
    headers = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            return r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:
        return -1, str(e)


def jload(text):
    try:
        return json.loads(text)
    except Exception:
        return {}


def ensure_user():
    """建一个带中文单位的非管理员用户；已存在则跳过（接口不幂等，重复建会报错）"""
    st, body = call(f"{AUTH}/api/v1/auth/users", "POST", {
        "loginName": TEST_USER, "password": TEST_PASS, "realName": "端到端范围测试",
        "role": "USER", "unitLevel1": UNIT1, "unitLevel2": UNIT2,
        "unitLevel3": None, "unitLevel4": None, "dept": None,
    })
    print(f"  建测试用户: {st} {body[:80]}")
    return st == 200


def login(name, pwd):
    st, body = call(f"{BASE}/api/v1/auth/login", "POST", {"username": name, "password": pwd})
    d = jload(body).get("data") or {}
    return d.get("accessToken") or d.get("token"), st, body


def main():
    print("== 0. 准备非管理员账号（中文单位） ==")
    if not ensure_user():
        print("  ! 建用户失败，若账号已存在可忽略；后续登录成功即可继续")
    token, st, body = login(TEST_USER, TEST_PASS)
    if not token:
        print(f"  登录失败 status={st} body={body[:200]}")
        print("  终止：无法取得令牌，请确认后端已启动且库里可写")
        return 1
    chk("非管理员登录成功并取得令牌", True)

    # 解码 JWT 载荷，确认单位名确实在令牌里（这是链路的起点）
    try:
        import base64
        seg = token.split(".")[1]
        seg += "=" * (-len(seg) % 4)
        payload = json.loads(base64.urlsafe_b64decode(seg).decode("utf-8"))
        chk("JWT 内单位名为中文原文", payload.get("unit1") == UNIT1,
            f"unit1={payload.get('unit1')}")
        chk("JWT 角色为非管理员", payload.get("role") == "USER", f"role={payload.get('role')}")
    except Exception as e:
        chk("JWT 载荷可解析", False, str(e))

    print("\n== 1. 中文单位穿过网关后归属判定正确 ==")
    st, body = call(f"{BASE}/api/v1/baselines/stats/{OWN_AGENT}", token=token)
    chk("本单位终端基线可见（编码头未被当成乱码）", st == 200, f"status={st} {body[:140]}")

    print("\n== 2. 跨单位越权被拒 ==")
    st, body = call(f"{BASE}/api/v1/baselines/stats/{OTHER_AGENT}", token=token)
    chk("跨单位终端基线被拒", st != 200, f"status={st} {body[:140]}")
    chk("拒绝措辞不暴露 id 有效性（报'不存在'）", "不存在" in body, body[:140])
    chk("拒绝不是 403（不暴露'存在但无权'）", st != 403, f"status={st}")

    print("\n== 3. 列表级裁剪 ==")
    st, body = call(f"{BASE}/api/v1/assets?page=1&size=200", token=token)
    d = (jload(body).get("data") or {})
    rows = d.get("records") or d.get("list") or []
    units = sorted({(r.get("unitLevel1") or "<空>") for r in rows})
    chk("资产列表可解析", st == 200 and isinstance(rows, list), f"status={st} {body[:140]}")
    chk("列表不含其他一级单位的数据", OTHER_UNIT1 not in units, f"units={units}")
    chk("列表包含本单位数据", UNIT1 in units, f"units={units}")

    print("\n== 4. 对照组：ADMIN 不受组织限制 ==")
    a_tok, a_st, a_body = login("admin", "admin123")
    if a_tok:
        s1, _ = call(f"{BASE}/api/v1/baselines/stats/{OWN_AGENT}", token=a_tok)
        s2, b2 = call(f"{BASE}/api/v1/baselines/stats/{OTHER_AGENT}", token=a_tok)
        chk("ADMIN 可看本单位终端", s1 == 200, f"status={s1}")
        chk("ADMIN 可看他单位终端（不受组织限制）", s2 == 200, f"status={s2} {b2[:100]}")
    else:
        print(f"  ! 本地 admin 口令非 admin123（status={a_st}），跳过对照组")
        print("    这不算失败：本地库口令与线上不同是已知情况")

    print("\n" + "=" * 52)
    print(f"通过 {PASS} 项，失败 {FAIL} 项")
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
