#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""线上端到端验证：模拟真实用户经 nginx(80) -> 网关(8000) -> 业务服务 的完整链路。

与 online_v2200_check.py 的分工：
  那个脚本在**容器内直连业务服务**，验的是业务逻辑是否正确；
  这个脚本走**公网入口**，验的是 nginx + 网关 + 鉴权 + 转发整条链路是否通。

为什么两者必须分开：直连能过、入口不通，是部署事故里最常见的一种
（路由没放行、nginx 没反代、环境变量没注入），此时只看直连会误判"上线成功"。
"""
import json
import os
import sys
import urllib.parse
import urllib.request

ENTRY = 'http://localhost'          # 公网入口（nginx 80）
PASS = FAIL = 0
FAILURES = []

# 显式清空代理：本机 shell 里配着 HTTP_PROXY=http://127.0.0.1:xxxxx，
# 而 NO_PROXY 只含 localhost，于是对线上 IP 的请求会先发给代理，
# 代理连不上就直接失败——表现成"线上全挂"，其实线上好得很。
# 测试脚本必须自己掌握网络路径，不能取决于跑它的人当前开了什么代理。
for _k in ('HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'http_proxy', 'https_proxy',
           'all_proxy', 'NO_PROXY', 'no_proxy'):
    os.environ.pop(_k, None)
_opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
urllib.request.install_opener(_opener)


def call(path, method='GET', body=None, token=None, base=ENTRY):
    url = base + path
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header('Accept', 'application/json')
    if data is not None:
        req.add_header('Content-Type', 'application/json')
    if token:
        req.add_header('Authorization', 'Bearer ' + token)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.loads(r.read().decode()), r.status
    except urllib.error.HTTPError as e:
        try:
            return json.loads(e.read().decode()), e.code
        except Exception:
            return None, e.code
    except Exception:
        return None, 0


def check(ok, label, detail=''):
    global PASS, FAIL
    if ok:
        PASS += 1
        print('  PASS  ' + label)
    else:
        FAIL += 1
        FAILURES.append('%s: %s' % (label, detail))
        print('  FAIL  ' + label + (('  <- ' + detail) if detail else ''))


def section(t):
    print()
    print('=' * 72)
    print(t)
    print('=' * 72)


def main():
    section('1. 公网入口可访问')
    r, st = call('/api/v1/auth/login', 'POST', {'username': '__probe__', 'password': '__x__'})
    check(st in (400, 401), 'nginx 已反代到网关（错误口令返回 4xx 而非连不上）',
          'HTTP %s' % st)

    section('2. 管理员登录')
    r, st = call('/api/v1/auth/login', 'POST', {'username': 'admin', 'password': 'admin123'})
    data = (r or {}).get('data') or {}
    keys = sorted(data.keys())
    print('  登录返回字段: %s' % keys)
    token = data.get('token') or data.get('accessToken')
    check(bool(token), '取得访问令牌', '字段=%s' % keys)
    if not token:
        print('  无法继续，后续用例跳过')
        print('\n通过 %d 项，失败 %d 项' % (PASS, FAIL))
        return 1

    section('3. 带令牌访问本次新增/改动能力')
    r, st = call('/api/v1/alerts?page=1&size=3', token=token)
    total = ((r or {}).get('data') or {}).get('total', -1)
    check((r or {}).get('code') == 200 and total > 0, '告警列表可达且有数据',
          'code=%s total=%s' % ((r or {}).get('code'), total))

    r, st = call('/api/v1/alerts/groups?page=1&size=3', token=token)
    groups = ((r or {}).get('data') or {}).get('records') or []
    check((r or {}).get('code') == 200 and len(groups) > 0, '事件归并列表可达',
          'code=%s 组数=%d' % ((r or {}).get('code'), len(groups)))

    if groups:
        g = max(groups, key=lambda x: x.get('occurrences') or 0)
        qs = urllib.parse.urlencode({
            'agentId': g['agentId'], 'threatType': g['threatType'],
            'title': g['title'], 'page': 1, 'size': 10})
        r2, _ = call('/api/v1/alerts/groups/members?' + qs, token=token)
        d2 = (r2 or {}).get('data') or {}
        rows = d2.get('records') or []
        check((r2 or {}).get('code') == 200 and len(rows) > 0,
              '事件明细经公网入口可取（本次核心功能）',
              'code=%s rows=%d' % ((r2 or {}).get('code'), len(rows)))
        check(d2.get('total') == g.get('occurrences'),
              '明细 total == 归并 occurrences',
              '%s vs %s' % (d2.get('total'), g.get('occurrences')))
        if rows:
            check(rows[0].get('id') is not None and rows[0].get('title') == g['title'],
                  '明细行内容属于该事件', str(rows[0])[:100])

    r, st = call('/api/v1/detections?page=1&size=3', token=token)
    check((r or {}).get('code') == 200, '检测发现（detections）经公网可达',
          'code=%s' % (r or {}).get('code'))

    r, st = call('/api/v1/notifications/unread', token=token)
    nd = (r or {}).get('data') or {}
    check((r or {}).get('code') == 200 and 'total' in nd,
          '通知中心（notifications）经公网可达', str(nd)[:100])

    r, st = call('/api/v1/insight/triage/queue?page=1&size=3', token=token)
    check((r or {}).get('code') == 200, '研判队列经公网可达',
          'code=%s' % (r or {}).get('code'))

    section('4. 未鉴权必须被拦（不能因为加了路由而放开）')
    for p in ('/api/v1/alerts?page=1&size=1', '/api/v1/detections?page=1&size=1',
              '/api/v1/notifications/unread', '/api/v1/insight/triage/queue?page=1&size=1'):
        r, st = call(p)
        check(st == 401, '无令牌访问 %s 返回 401' % p.split('?')[0], 'HTTP %s' % st)

    print()
    print('=' * 72)
    print('通过 %d 项，失败 %d 项' % (PASS, FAIL))
    for f in FAILURES:
        print('  - ' + f)
    print('=' * 72)
    return 0 if FAIL == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
