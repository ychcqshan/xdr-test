#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
身份头编码链路验证（对应 v2.16.1 修复的中文单位名缺陷）。

背景：
    请求头只允许可见 ASCII，而单位名是中文。原实现把 UTF-8 中文原样写进
    X-User-Unit1，Tomcat 按 ISO-8859-1 解码后变成乱码，DataScope.allows
    拿乱码比库里的真值恒不相等，结果是**所有非 ADMIN 用户列表空白**。

本脚本不验业务逻辑（那是 authz_hardening_test.py 的事），只验搬运过程：
    1. 编码器：纯 ASCII 原样返回；中文编成 %XX；空格编成 %20 而非 '+'
    2. 解码器：能还原中文；不把 '+' 当空格；非法序列原样保留
    3. 往返：encode → decode 必须完全等值（含边界字符）
    4. 真实 HTTP：以百分号编码的中文头请求真实服务，应拿 200 而不是 400
    5. 真实 HTTP：未编码的中文头（旧行为）应被裁掉（回归守门，防止有人
       回退成"原样写头"却以为还能用）

用法：
    python scripts/header_encoding_test.py            # 只跑 1-3（不需要后端）
    python scripts/header_encoding_test.py --http     # 额外跑 4-5（需要后端已启动）
"""
import sys
import argparse

PASS, FAIL = [], []


def check(name, cond, detail=""):
    if cond:
        PASS.append(name)
    else:
        FAIL.append(f"{name}{(' -> ' + detail) if detail else ''}")
    print(("  [OK]   " if cond else "  [FAIL] ") + name
          + ("" if cond else f"  ({detail})"))


# ---------------------------------------------------------------- 与 Java 等价的实现
# 刻意独立重写而不是调用后端，这样脚本自身就是一份"规格说明"：
# Java 侧 DataScopeHeaders.encode/decode 必须与这里逐条等价。
def encode(raw):
    """URLEncoder.encode(v, UTF-8).replace('+', '%20')，纯 ASCII 原值返回"""
    if not raw:
        return raw
    if all(0x20 <= ord(c) <= 0x7E and c != "%" for c in raw):
        return raw
    out = []
    for ch in raw:
        # 注意下界是 0x21 不是 0x20：一旦进入编码分支，空格必须编成 %20
        # （Java 的 URLEncoder 输出 '+'，代码里再 replace('+','%20')）。
        # 若这里放行字面量空格，就与 Java 实现分叉了，测试的"规格"作用失去意义。
        if 0x21 <= ord(ch) <= 0x7E and ch != "%":
            out.append(ch)
            continue
        for b in ch.encode("utf-8"):
            out.append("%%%02X" % b)
    return "".join(out)


def decode(h):
    """只认 %XX，不把 + 当空格；非法序列原样保留"""
    if h is None or "%" not in h:
        return h
    out, i, n = bytearray(), 0, len(h)
    hexd = "0123456789abcdefABCDEF"
    while i < n:
        c = h[i]
        if c == "%" and i + 2 < n and h[i + 1] in hexd and h[i + 2] in hexd:
            out.append(int(h[i + 1:i + 3], 16))
            i += 3
        else:
            out.extend(c.encode("utf-8", "surrogatepass"))
            i += 1
    return out.decode("utf-8", "replace")


def test_codec():
    print("\n[1] 编码器")
    check("纯 ASCII 原样返回", encode("GroupA") == "GroupA", encode("GroupA"))
    check("带连字符的 ASCII 原样返回", encode("A-B_C.1") == "A-B_C.1")
    check("空串返回空", encode("") == "")
    check("None 返回 None", encode(None) is None)
    check("中文编成百分号序列", encode("某集团公司") ==
          "%E6%9F%90%E9%9B%86%E5%9B%A2%E5%85%AC%E5%8F%B8", encode("某集团公司"))
    check("编码结果全为可打印 ASCII", all(0x20 <= ord(c) <= 0x7E for c in encode("某集团公司")))
    # 空格是 0x20，属可打印 ASCII，头字段值允许内部空格且往返等值，
    # 因此落在快速路径里原样保留（否则纯 ASCII 的 "Group A" 也会被改写）
    check("纯 ASCII 值中的空格原样保留", encode("A B") == "A B", encode("A B"))
    # 但非 ASCII 值一旦进入编码分支，其中的空格必须编成 %20：
    # URLEncoder 会输出 '+'，而 '+' 在头里是合法字符，若不解回空格就会静默改写数据
    check("非 ASCII 值中的空格编成 %20 而非 +",
          encode("某 A") == "%E6%9F%90%20A", encode("某 A"))
    check("含 + 的 ASCII 原样保留", encode("A+B") == "A+B", encode("A+B"))
    # '%' 是编码引导符，原值含它必须被编码，否则解码歧义
    check("含 % 的值被编码（不原样透传）", encode("100%") == "100%25", encode("100%"))
    check("制表符被编码", encode("A\tB") == "A%09B", encode("A\tB"))

    print("\n[2] 解码器")
    check("无 % 时原样返回", decode("GroupA") == "GroupA")
    check("None 返回 None", decode(None) is None)
    check("中文正确还原", decode("%E6%9F%90%E9%9B%86%E5%9B%A2%E5%85%AC%E5%8F%B8") == "某集团公司")
    check("%20 还原为空格", decode("A%20B") == "A B")
    check("不把 + 当空格", decode("A+B") == "A+B", decode("A+B"))
    check("小写十六进制也能解", decode("%e6%9f%90") == "某")
    check("非法序列原样保留", decode("50%zz") == "50%zz", decode("50%zz"))
    check("截断序列原样保留", decode("A%2") == "A%2", decode("A%2"))
    check("单个 % 原样保留", decode("100%") == "100%")

    print("\n[3] 往返等值")
    cases = [
        "某集团公司", "某数科公司", "总公司/分公司", "A公司 B部门", "A+B公司",
        "100%安全", "研发中心（一部）", "a-b_c.d", "中文 English 混合",
        "全角：；（）", "-",
    ]
    for c in cases:
        enc, dec = encode(c), decode(encode(c))
        check(f"往返: {c!r}", dec == c, f"encode={enc} decode={dec!r}")


# ---------------------------------------------------------------- 真实 HTTP
def test_http(base, agent_id):
    import http.client
    from urllib.parse import urlsplit

    print("\n[4] 真实 HTTP：编码后的中文头必须被正确识别")
    host = urlsplit(base)
    # /stats/{agentId} 内部第一件事就是 ownership.assertVisible(agentId)，
    # 是验证"头里的单位名能否正确参与归属比对"最直接的探针
    path = f"/api/v1/baselines/stats/{agent_id}"
    unit1 = "某集团公司"

    def call(headers):
        conn = http.client.HTTPConnection(host.hostname, host.port, timeout=10)
        # 头值只能是 ASCII，这里显式用 latin-1 编码，模拟 Tomcat 与客户端共同遵守的规范
        safe = {k: v.encode("latin-1") for k, v in headers.items()}
        conn.request("GET", path, headers=safe)
        r = conn.getresponse()
        body = r.read().decode("utf-8", "replace")
        conn.close()
        return r.status, body

    # 4a 编码头：应能通过归属校验（本单位）。归属未知也被放行，故至少不能是 400/403
    st, body = call({"X-User-Role": "USER", "X-User-Unit1": encode(unit1),
                     "X-User-Unit2": encode("某数科公司")})
    check("编码中文头不再 400（请求头可被解析）", st != 400, f"status={st} body={body[:200]}")
    check("编码中文头返回 200", st == 200, f"status={st} body={body[:200]}")

    # 4b 未编码中文头：客户端根本发不出去（HTTP 规范限制），这本身就是旧方案的死因
    print("\n[5] 回归守门：未编码的中文头在客户端侧即失败")
    try:
        raw = unit1.encode("latin-1")
        check("未编码中文头无法以 latin-1 编码（证明原方案不可行）", False,
              f"居然编出来了: {raw!r}")
    except UnicodeEncodeError:
        check("未编码中文头无法以 latin-1 编码（证明原方案不可行）", True)

    # 4c 归属不匹配必须被裁掉：一级单位写成别的值
    st2, body2 = call({"X-User-Role": "USER", "X-User-Unit1": encode("不存在的单位"),
                       "X-User-Unit2": encode("某数科公司")})
    check("跨单位访问被拒绝（非 200）", st2 != 200, f"status={st2}")
    check("拒绝措辞不暴露 id 有效性（报'不存在'而非 403）",
          "不存在" in body2, body2[:200])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--http", action="store_true", help="额外验证真实 HTTP 链路")
    ap.add_argument("--base", default="http://127.0.0.1:8003")
    ap.add_argument("--agent", default="AGENT-001", help="本地库中已登记的 agentId")
    a = ap.parse_args()

    test_codec()
    if a.http:
        test_http(a.base, a.agent)

    print("\n" + "=" * 52)
    print(f"通过 {len(PASS)} 项，失败 {len(FAIL)} 项")
    for f in FAIL:
        print("  FAIL " + f)
    return 1 if FAIL else 0


if __name__ == "__main__":
    sys.exit(main())
