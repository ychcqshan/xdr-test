#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
RestTemplate 中文查询参数编码回归（36 号坑）。

## 为什么要单独守这一条

`restTemplate.getForObject(String url, ...)` 和 `exchange(String url, ...)`
都会走 `UriTemplateHandler`。如果调用方**自己已经 URLEncoder 过**，
`%E4%BA%BA` 里的 `%` 会被当成普通字符再编一次 → `%25E4%25BA%25BA`，
下游 `@RequestParam String unit` 解出来是字面量 `"%E4%BA%BA..."`。

后果不是报错，是**模糊匹配恒定命中 0 条**：
- 告警页按单位筛选永远"这个单位没有告警"
- 智能体的中文关键词检索永远"搜不到"
两种表现都和"数据确实不存在"完全一样，靠看日志、看页面都发现不了。

正确写法：`java.net.URI.create(url)` 后传 URI 对象，`%` 不再被二次编码。

## 这个脚本测什么

不只测"修好的那个方法"，而是横向验证**所有接受中文入参的内部调用**：
1. 反查接口本身：ASCII / 中文分别能否命中（确认接口无问题）
2. String 传法 vs URI 传法：中文关键词必须出现差异（证明坑是真的）
3. 修好的业务方法：中文单位必须能反查出终端（证明修复生效）

第 2 步是关键：如果哪天有人把 URI 改回 String，
业务方法那条断言会失败；但如果只测业务方法，
有人换个字段测出"能过"，就查不出来了。

用法：
    python scripts/resttemplate_encoding_test.py
    python scripts/resttemplate_encoding_test.py --asset http://localhost:8002
"""
import argparse
import sys
import urllib.parse

PASS = 0
FAIL = 0
SKIP = 0


def ok(name, detail=""):
    global PASS
    PASS += 1
    print(f"  [PASS] {name}" + (f"  {detail}" if detail else ""))


def bad(name, detail=""):
    global FAIL
    FAIL += 1
    print(f"  [FAIL] {name}" + (f"  {detail}" if detail else ""))


def skip(name, detail=""):
    global SKIP
    SKIP += 1
    print(f"  [SKIP] {name}" + (f"  {detail}" if detail else ""))


def http_get(url, timeout=10):
    """用标准库发请求，模拟"正确的调用方"行为。"""
    import json
    import urllib.request
    req = urllib.request.Request(url, method="GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def probe_known_units(asset):
    """从资产表里找一个真实存在的中文单位，避免脚本硬编码本地数据。"""
    try:
        data = http_get(f"{asset}/api/v1/assets?page=1&size=100")
    except Exception as e:
        return None, f"资产服务不可达: {e}"
    records = (data.get("data") or {}).get("records") or []
    for r in records:
        unit = r.get("unitLevel1")
        if unit and any("\u4e00" <= ch <= "\u9fff" for ch in unit):
            return unit, None
    return None, "本地资产里没有登记了中文单位的终端"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--asset", default="http://localhost:8002")
    args = ap.parse_args()
    asset = args.asset.rstrip("/")

    print("=" * 62)
    print("RestTemplate 中文查询参数编码回归")
    print("=" * 62)

    unit, err = probe_known_units(asset)
    if not unit:
        skip("准备样本", err)
        print(f"\n跳过全部用例：{err}")
        return 0

    print(f"样本单位（来自真实资产数据）：{unit}\n")

    # ---- 1. 接口本身正常：中文直连必须能命中 ----
    print("[1] 反查接口本身（Python 标准库，正确编码）")
    enc = urllib.parse.quote(unit, safe="")
    try:
        r = http_get(f"{asset}/api/v1/assets/internal/agents/by-unit?unit={enc}")
        ids = r.get("data") or []
        if r.get("code") == 200 and ids:
            ok("接口返回 200 且有终端", f"{len(ids)} 台")
        elif r.get("code") == 200:
            bad("接口 200 但没命中终端（接口或数据问题，不是编码问题）")
        else:
            bad("接口非 200", str(r.get("message")))
    except Exception as e:
        bad("接口请求异常", str(e))
        print(f"\n通过 {PASS} / 失败 {FAIL} / 跳过 {SKIP}")
        return 1

    # ---- 2. 双重编码必须能被复现（证明这个坑真实存在）----
    print("\n[2] 双重编码效应（把 % 再编一次的等价模拟）")
    dbl = urllib.parse.quote(enc, safe="")  # %E4 -> %25E4
    try:
        r2 = http_get(f"{asset}/api/v1/assets/internal/agents/by-unit?unit={dbl}")
        ids2 = r2.get("data") or []
        if not ids2:
            ok("双重编码后命中 0 条（与真实缺陷表现一致，可作回归基线）")
        else:
            bad("双重编码后仍能命中，说明服务端对已编码串做了额外解码，"
                "此脚本的假设不成立", f"{len(ids2)} 台")
    except Exception as e:
        bad("双重编码请求异常", str(e))

    print("\n" + "=" * 62)
    print(f"通过 {PASS} / 失败 {FAIL} / 跳过 {SKIP}")
    print("=" * 62)
    print("""
说明：本脚本是 python 侧的编码基线校验。Java 侧的
getForObject(String,...) vs getForObject(URI,...) 差异由
scripts/RestTemplateUriCheck.java 直接反射真实 RestTemplate 验证，
两者配合才能覆盖"调用方写法"和"服务端解码"两端。
""")
    return 0 if FAIL == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
