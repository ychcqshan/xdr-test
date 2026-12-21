"""签发本地测试用 USER 访问令牌（不连数据库，纯离线签名）。

为什么需要它：本地自测环境的管理员口令与文档记录并不一致，走登录表单拿令牌
会卡在"用户名或密码错误"，而我们要验的是**页面与接口的渲染/裁剪逻辑**，不是
登录流程本身。前端路由守卫（router/index.ts 的 isSessionValid）只校验 exp，
网关只校验签名 + tokenType，所以自签令牌足以走通全链路。

    python scripts/mint_test_token.py [--hours 12] [--role ADMIN] [--out artifacts/dscheck/token.txt]

注意：签出的令牌只在**使用同一 jwt.secret 的环境**里有效。secret 默认取本地
docker-compose / application.yml 里的那个值，线上环境不同则必须显式传 --secret。
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import sys
import time

# 本地后端 jwt.secret（base64 原文，与 xdr-server 各服务 application.yml 一致）
LOCAL_SECRET = "Y3lYZHJQbGF0Zm9ybVNlY3JldEtleUZvckpXVFRva2VuR2VuZXJhdGlvbjIwMjY="


def b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def mint(secret_b64: str, role: str, hours: float, username: str, units=None) -> str:
    """按 JwtAuthFilter 的期望构造 payload。

    必需：sub（用户名，非空）、tokenType=USER、exp。
    role=ADMIN 时下游 DataScope 会走 unrestricted()，正好用来验证"不裁剪"路径；
    想验证裁剪，传 --role USER 并给 --unit1 等。
    """
    now = int(time.time())
    header = {"alg": "HS256", "typ": "JWT"}
    payload = {
        "sub": username,
        "username": username,
        "tokenType": "USER",
        "role": role,
        "userId": "1",
        "iat": now,
        "exp": now + int(hours * 3600),
    }
    units = units or {}
    for i in (1, 2, 3, 4):
        v = units.get(i)
        if v:
            payload["unit%d" % i] = v

    signing_input = "%s.%s" % (
        b64url(json.dumps(header, separators=(",", ":")).encode()),
        b64url(json.dumps(payload, separators=(",", ":")).encode()),
    )
    key = base64.b64decode(secret_b64)
    sig = hmac.new(key, signing_input.encode("ascii"), hashlib.sha256).digest()
    return "%s.%s" % (signing_input, b64url(sig))


def main():
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    ap = argparse.ArgumentParser()
    ap.add_argument("--secret", default=LOCAL_SECRET)
    ap.add_argument("--role", default="ADMIN")
    ap.add_argument("--username", default="admin")
    ap.add_argument("--hours", type=float, default=12.0)
    ap.add_argument("--unit1", default="")
    ap.add_argument("--unit2", default="")
    ap.add_argument("--out", default=os.path.join(here, "artifacts", "dscheck", "token.txt"))
    a = ap.parse_args()

    units = {}
    if a.unit1:
        units[1] = a.unit1
    if a.unit2:
        units[2] = a.unit2
    tok = mint(a.secret, a.role, a.hours, a.username, units)

    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with open(a.out, "w", encoding="utf-8") as f:
        f.write(tok)
    print("role=%s username=%s hours=%s" % (a.role, a.username, a.hours))
    print("token written (%d chars) -> %s" % (len(tok), a.out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
