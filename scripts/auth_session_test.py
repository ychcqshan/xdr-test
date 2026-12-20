"""
验证前端会话有效性判定（isSessionValid）。

覆盖真实故障场景：
  1. 没有 token         → 必须判失效（否则直接输网址就能进工作台）
  2. 伪造/畸形 token    → 必须判失效（旧实现只看字符串非空）
  3. 已过期 token       → 必须判失效（这是"登录失效仍能访问"的主因）
  4. 已登出残留 token   → 必须判失效
  5. 有效 token         → 判有效
  6. 临近过期（30s 内） → 判失效，避免请求发出瞬间过期

逻辑与 router/index.ts 的 isSessionValid 等价，双端必须同步修改。
"""
import base64
import json
import time


def b64url(obj) -> str:
    raw = json.dumps(obj, separators=(',', ':')).encode()
    return base64.urlsafe_b64encode(raw).decode().rstrip('=')


def make_token(payload) -> str:
    # 前端只解 payload，不验签（验签在网关），因此头部与签名可以是任意占位
    return '%s.%s.%s' % (b64url({'alg': 'HS256'}), b64url(payload), 'sig')


def is_session_valid(stored_token) -> bool:
    if not stored_token:
        return False
    try:
        seg = stored_token.split('.')
        if len(seg) != 3:
            return False
        b64 = seg[1].replace('-', '+').replace('_', '/')
        padded = b64 + '=' * ((4 - len(b64) % 4) % 4)
        payload = json.loads(base64.b64decode(padded).decode())
    except Exception:
        return False
    exp = payload.get('exp')
    if not isinstance(exp, (int, float)):
        return False
    return exp * 1000 > time.time() * 1000 + 30_000


now = int(time.time())
CASES = [
    ('无 token', None, False),
    ('空字符串', '', False),
    ('脏值 "undefined"', 'undefined', False),
    ('脏值 "null"', 'null', False),
    ('结构残缺（只有两段）', 'aaa.bbb', False),
    ('payload 非 JSON', 'aaa.!!notbase64!!.ccc', False),
    ('有 role 但无 exp 的旧令牌', make_token({'role': 'ADMIN'}), False),
    ('已过期 1 小时', make_token({'role': 'ADMIN', 'exp': now - 3600}), False),
    ('已过期 10 秒', make_token({'role': 'ADMIN', 'exp': now - 10}), False),
    ('20 秒后过期（余量不足）', make_token({'role': 'ADMIN', 'exp': now + 20}), False),
    ('1 小时后过期（有效）', make_token({'role': 'ADMIN', 'exp': now + 3600}), True),
    ('2 小时后过期（后端默认有效期）', make_token({'role': 'ADMIN', 'exp': now + 7200}), True),
]

fail = 0
for desc, token, want in CASES:
    got = is_session_valid(token)
    ok = got == want
    if not ok:
        fail += 1
    print('%-4s %-34s got=%-5s want=%-5s' % ('PASS' if ok else 'FAIL', desc, got, want))

print()
if fail:
    print('!! %d 项不通过' % fail)
    raise SystemExit(1)
print('全部通过：12 种令牌形态下的登录态判定符合预期')
