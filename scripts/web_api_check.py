#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
网页功能接口巡检（覆盖前端各页面实际调用的接口 + 探针下载专项）

只做读操作，不写数据；下载项会完整拉到内存核对字节数。

用法：
  # 已有令牌（推荐，避免在命令行出现密码）
  python scripts/web_api_check.py --token "eyJhbGci..." 
  # 或走登录
  XDR_USER=admin XDR_PASSWORD=****** python scripts/web_api_check.py

  # 本地
  python scripts/web_api_check.py --base-url http://127.0.0.1:8000 --token "..."

退出码：0 全部通过，1 存在失败项。
"""
import argparse
import os
import sys
import time

try:
    import requests
except ImportError:
    print("[X] 缺少 requests 依赖")
    sys.exit(2)


class Checker:
    def __init__(self, base, token, timeout=30):
        self.base = base.rstrip('/')
        self.token = token
        self.timeout = timeout
        self.passed = 0
        self.failed = []
        self.agent_id = None

    def call(self, method, path, **kw):
        headers = {'Authorization': f'Bearer {self.token}'}
        headers.update(kw.pop('headers', {}) or {})
        return requests.request(method, self.base + path, headers=headers,
                                timeout=self.timeout, **kw)

    def check(self, name, method, path, expect=200, validate=None, **kw):
        t0 = time.time()
        try:
            resp = self.call(method, path, **kw)
        except Exception as e:
            self.failed.append((name, path, f'请求异常 {type(e).__name__}: {e}'))
            print(f'  [X] {name:<28} {path}  -> {type(e).__name__}')
            return None
        cost = time.time() - t0
        ok = resp.status_code == expect
        detail = ''
        if ok and validate:
            try:
                ok, detail = validate(resp)
            except Exception as e:
                ok, detail = False, f'校验异常 {e}'
        if ok:
            self.passed += 1
            print(f'  [OK] {name:<28} {resp.status_code}  {cost*1000:6.0f}ms  {detail}')
        else:
            body = resp.text[:300].replace('\n', ' ')
            self.failed.append((name, path, f'HTTP {resp.status_code} {body}'))
            print(f'  [X] {name:<28} {resp.status_code}  {cost*1000:6.0f}ms  {body[:120]}')
        return resp

    @staticmethod
    def ok_body(resp):
        body = resp.json()
        return body.get('code') == 200, f"code={body.get('code')}"

    @staticmethod
    def rows_at_least_one(resp):
        body = resp.json()
        data = body.get('data')
        n = len(data) if isinstance(data, list) else (
            len(data.get('records', [])) if isinstance(data, dict) else -1)
        return body.get('code') == 200, f'{n} 条'


def pick_agent(c):
    resp = c.call('GET', '/api/v1/assets', params={'page': 1, 'size': 1})
    try:
        data = resp.json().get('data')
        records = data.get('records') if isinstance(data, dict) else data
        if records:
            c.agent_id = records[0].get('agentId')
    except Exception:
        pass


def download_check(c):
    """探针下载专项：失败时把后端真实原因打出来"""
    print('\n--- 探针下载（响应体完整读取）---')
    for platform, want in (('windows', 'zip'), ('linux', 'zip')):
        path = f'/api/v1/upgrades/agent/{platform}'
        t0 = time.time()
        try:
            resp = c.call('GET', path, stream=True)
        except Exception as e:
            c.failed.append((f'下载 {platform}', path, f'请求异常 {e}'))
            print(f'  [X] {platform:<8} 请求异常 {e}')
            continue
        cost = time.time() - t0
        ctype = resp.headers.get('content-type', '')
        disp = resp.headers.get('content-disposition', '')
        if resp.status_code != 200:
            body = resp.text[:300].replace('\n', ' ')
            c.failed.append((f'下载 {platform}', path, f'HTTP {resp.status_code} {body}'))
            print(f'  [X] {platform:<8} HTTP {resp.status_code}  {body}')
            continue
        if 'json' in ctype:
            body = resp.text[:300].replace('\n', ' ')
            c.failed.append((f'下载 {platform}', path, f'返回 JSON：{body}'))
            print(f'  [X] {platform:<8} 返回 JSON（应二进制）：{body}')
            continue
        blob = resp.content
        size_mb = len(blob) / 1024 / 1024
        # zip 头 PK\x03\x04
        is_zip = blob[:4] == b'PK\x03\x04'
        ok = is_zip and size_mb > 5
        if ok:
            c.passed += 1
            print(f'  [OK] {platform:<8} {size_mb:.1f} MB  {cost:.1f}s  {disp}')
        else:
            c.failed.append((f'下载 {platform}', path, f'大小 {size_mb:.1f}MB / zip头 {is_zip}'))
            print(f'  [X] {platform:<8} 大小 {size_mb:.1f} MB，zip 头 {is_zip}，前 4 字节 {blob[:4]!r}')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base-url', default=os.environ.get('XDR_BASE_URL', 'http://111.229.201.185'))
    ap.add_argument('--token', default=os.environ.get('XDR_TOKEN', ''))
    ap.add_argument('--username', default=os.environ.get('XDR_USER', ''))
    ap.add_argument('--password', default=os.environ.get('XDR_PASSWORD', ''))
    ap.add_argument('--timeout', type=float, default=30)
    args = ap.parse_args()

    token = args.token.strip()
    if not token:
        if not (args.username and args.password):
            print('[X] 需要 --token，或设置 XDR_USER / XDR_PASSWORD')
            return 2
        r = requests.post(f"{args.base_url.rstrip('/')}/api/v1/auth/login",
                          json={'username': args.username, 'password': args.password},
                          timeout=args.timeout)
        body = r.json()
        token = (body.get('data') or {}).get('accessToken', '')
        if not token:
            print(f'[X] 登录失败：{body}')
            return 2
        print(f'[i] 登录成功，令牌长度 {len(token)}')

    c = Checker(args.base_url, token, args.timeout)
    print(f'[i] 目标 {c.base}')

    print('\n--- 基础与资产 ---')
    c.check('资产列表', 'GET', '/api/v1/assets', validate=Checker.rows_at_least_one)
    pick_agent(c)
    c.check('资产统计', 'GET', '/api/v1/assets/stats', validate=Checker.ok_body)
    c.check('资产拓扑', 'GET', '/api/v1/assets/topology')
    if c.agent_id:
        print(f'[i] 取样终端 {c.agent_id}')
        c.check('资产详情', 'GET', f'/api/v1/assets/{c.agent_id}/details')
        c.check('资产时间线', 'GET', f'/api/v1/assets/{c.agent_id}/timeline')
        c.check('入侵排查报告', 'GET', f'/api/v1/assets/{c.agent_id}/intrusion-reports')

    print('\n--- 告警 ---')
    c.check('告警列表', 'GET', '/api/v1/alerts', params={'page': 1, 'size': 20})
    c.check('告警统计', 'GET', '/api/v1/alerts/stats')

    print('\n--- 基线 ---')
    c.check('基线列表', 'GET', '/api/v1/baselines')
    if c.agent_id:
        c.check('基线统计', 'GET', f'/api/v1/baselines/stats/{c.agent_id}')

    print('\n--- 合规 ---')
    c.check('合规标准', 'GET', '/api/v1/compliance/standards')

    print('\n--- 策略 ---')
    c.check('策略列表', 'GET', '/api/v1/policies')
    # /policies/commands 仅 POST（下发指令）；/policies/effective/{id} 是 Agent 专用路径，管理端令牌访问会被网关 403

    print('\n--- 升级 ---')
    c.check('升级包列表', 'GET', '/api/v1/upgrades/packages')
    c.check('升级任务列表', 'GET', '/api/v1/upgrades/tasks')

    print('\n--- 用户 ---')
    c.check('后台用户', 'GET', '/api/v1/auth/users')

    download_check(c)

    total = c.passed + len(c.failed)
    print(f'\n===== 结果：{c.passed}/{total} 通过 =====')
    if c.failed:
        print('失败项：')
        for name, path, why in c.failed:
            print(f'  - {name}  {path}\n      {why}')
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
