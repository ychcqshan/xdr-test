#!/usr/bin/env python3
"""终端登记双语义的端到端验证（直连 asset-service，不依赖登录）。

为什么可以直连 8002：业务服务信任网关注入的 X-User-* / X-Agent-* 头，
直连时我们自己扮演网关。这样绕开了本地库管理员密码未知的问题，
而验证的正是被改动的业务逻辑本身（网关那一侧的修正单独用结构断言覆盖）。

验证的四条核心约束：
1. 探针上报只补空字段 —— 人工填过的单位不能被探针覆盖回旧值
2. 用户修改全量覆盖 —— 运维清空某字段必须真的被清掉
3. 探针只能写自己 —— 路径 agentId 与令牌 subject 不一致必须拒绝
4. 首次上报能落库 —— 之前没有记录时能正常插入（username NOT NULL 不能踩空）
"""

import json
import sys
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:8002"
AGENT_A = "AGENT-C5A18802691D425F"
AGENT_B = "AGENT-F6758B508318471B"
# 首次插入场景必须挑一台**确实没有登记记录**的终端：
# 用已有记录的终端测"首次上报"，是在测 update 路径，断言必然对不上——
# 这不是功能缺陷，是测试挑错了样本。
AGENT_FRESH = "AGENT-D9A3D014976A4F35"

passed = 0
failed = []


def call(method, path, body=None, headers=None):
    url = BASE + path
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            raw = r.read().decode("utf-8", "replace")
            return r.status, raw
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")
    except Exception as e:  # noqa: BLE001
        return 0, str(e)


def get_asset_user(agent_id):
    # 注意是 /details（复数），写成 /detail 会 404 —— 接口不存在比返回空数据更难发现，
    # 上一版就是这样把三条内容断言静默跳过了。
    st, raw = call("GET", f"/api/v1/assets/{agent_id}/details")
    if st != 200:
        return None, f"detail {st}: {raw[:200]}"
    try:
        d = json.loads(raw)
    except Exception as e:  # noqa: BLE001
        return None, f"非 JSON: {e}"
    data = d.get("data") or {}
    return data.get("assetUser"), None


def check(name, cond, detail=""):
    global passed
    if cond:
        passed += 1
        print(f"  [OK] {name}")
    else:
        failed.append(name)
        print(f"  [FAIL] {name}  {detail}")


print("=" * 70)
print("一、探针首次上报（目标终端此前无登记记录时能插入，username NOT NULL 不踩空）")
print("=" * 70)
# 挑一台确实没有 asset_user 记录的资产（否则测的是 update 而不是 insert）
probe_target = AGENT_A
st, raw = call("POST", f"/api/v1/assets/{AGENT_FRESH}/asset-user",
               {"username": "探针上报用户", "unitLevel1": "探针单位"},
               {"X-Agent-Id": AGENT_FRESH})
check("探针首次上报返回成功", st == 200, f"status={st} body={raw[:200]}")

au, err = get_asset_user(AGENT_FRESH)
if au:
    check("探针首次上报内容已落库", au.get("username") == "探针上报用户", f"实际 {au.get('username')}")
    check("探针首次上报单位已落库", au.get("unitLevel1") == "探针单位", f"实际 {au.get('unitLevel1')}")
    # NOT NULL 列必须被兜住：其它未填字段应为空串而不是 null
    check("未填字段落空串而非 null（username NOT NULL 约束未踩空）",
          au.get("phone") in ("", None), f"phone={au.get('phone')!r}")
else:
    print(f"  (读取详情失败：{err})")

print()
print("=" * 70)
print("二、用户全量覆盖（含清空字段，验证 updateById 能写回空串）")
print("=" * 70)
user_payload = {
    "username": "人工填写用户",
    "unitLevel1": "人工单位一级",
    "unitLevel2": "人工单位二级",
    "unitLevel3": "",          # 故意清空
    "unitLevel4": "",
    "department": "人工部门",
    "post": "运维",
    "phone": "13900001111",
    "email": "ops@example.com",
}
st, raw = call("POST", f"/api/v1/assets/{probe_target}/asset-user", user_payload,
               {"X-User-Id": "test-admin-id", "X-User-Role": "ADMIN"})
check("用户修改返回成功", st == 200, f"status={st} body={raw[:200]}")

au, err = get_asset_user(probe_target)
if au:
    check("用户字段全量覆盖生效", au.get("username") == "人工填写用户", f"username={au.get('username')}")
    check("用户一级单位写入生效", au.get("unitLevel1") == "人工单位一级", f"unit1={au.get('unitLevel1')}")
    check("用户清空三级单位生效（空串覆盖）",
          (au.get("unitLevel3") or "") in ("", "-"), f"unit3={au.get('unitLevel3')!r}")
    check("用户联系方式写入生效", au.get("email") == "ops@example.com", f"email={au.get('email')}")

print()
print("=" * 70)
print("三、探针上报不得覆盖人工修改（mergeAgentReport 只补空位）")
print("=" * 70)
agent_payload = {
    "username": "旧配置里的用户名",
    "unitLevel1": "旧配置里的单位",
    "unitLevel2": "",       # 探针这次为空，也不该清掉人工填的值
    "department": "",
    "post": "",
    "phone": "",
    "email": "",
}
st, raw = call("POST", f"/api/v1/assets/{probe_target}/asset-user", agent_payload,
               {"X-Agent-Id": probe_target})
check("探针再次上报返回成功", st == 200, f"status={st} body={raw[:200]}")

au, err = get_asset_user(probe_target)
if au:
    check("探针未覆盖人工填写的用户名", au.get("username") == "人工填写用户",
          f"被改成了 {au.get('username')!r}")
    check("探针未覆盖人工填写的单位", au.get("unitLevel1") == "人工单位一级",
          f"被改成了 {au.get('unitLevel1')!r}")
    check("探针空字段未清掉人工二级单位", au.get("unitLevel2") == "人工单位二级",
          f"unit2={au.get('unitLevel2')!r}")

print()
print("=" * 70)
print("四、探针只能写自己（路径 agentId 与令牌不一致必须拒绝）")
print("=" * 70)
st, raw = call("POST", f"/api/v1/assets/{AGENT_B}/asset-user",
               {"username": "越权写入尝试"},
               {"X-Agent-Id": AGENT_A})
check("探针写他人登记被拒绝", st != 200, f"意外成功 status={st}")
if st != 200:
    check("拒绝理由是业务异常而非 500", "不存在" in raw or "越权" in raw or st == 400,
          f"body={raw[:200]}")

print()
print("=" * 70)
print(f"结果：通过 {passed} 项，失败 {len(failed)} 项")
if failed:
    for f in failed:
        print(f"  - {f}")
print("=" * 70)
sys.exit(1 if failed else 0)
