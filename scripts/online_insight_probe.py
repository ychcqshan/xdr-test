#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""在线上 insight 上问一组问题，观察实际回答质量与降级原因。

目的：判断"像弱智"是模型没工作（403/超时/回退规则引擎），
还是模型在工作但设计不好。两者的重构方向完全不同。
"""
import json
import os
import sys
import time
import urllib.request

BASE = 'http://111.229.201.185'
# Windows 的 python 看不到 /tmp，用项目内目录传参
TMP = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), '.tmp-insight')
TOKEN = open(os.path.join(TMP, 'token.txt')).read().strip()
SID = open(os.path.join(TMP, 'sid.txt')).read().strip()

QUESTIONS = [
    '现在系统整体安全状况怎么样',
    '有哪些高危告警还没处理',
    '帮我分析一下最近一周的告警趋势',
    'AGENT-C5A18802691D425F 这台机器有什么风险',
]


def post(path, payload, timeout=180):
    req = urllib.request.Request(
        BASE + path,
        data=json.dumps(payload).encode('utf-8'),
        headers={'Content-Type': 'application/json', 'Authorization': 'Bearer ' + TOKEN},
        method='POST')
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.load(r)


for q in QUESTIONS:
    print('=' * 80)
    print('问：' + q)
    t0 = time.time()
    try:
        res = post('/api/v1/insight/chat/sessions/%s/messages' % SID, {'content': q})
    except Exception as e:
        print('  请求失败: %r' % (e,))
        continue
    dt = time.time() - t0

    d = res.get('data') or res
    # 真实结构：data.message 是助手消息，answer 字段是正文，
    # content 是一句话摘要，两者并存（这本身是个设计问题）
    msg = d.get('message') if isinstance(d, dict) else None
    ans = msg if isinstance(msg, dict) else {}

    print('  耗时: %.1fs' % dt)
    print('  mode=%s  intent=%s  role=%s  confidence=%s' % (
        ans.get('mode'), ans.get('intent'), ans.get('agentRole'), ans.get('confidence')))
    if ans.get('llmFallback'):
        print('  llmFallback=%s' % ans.get('llmFallback'))

    content = ans.get('answer') or ans.get('content') or ''
    print('  正文长度=%d' % len(content))
    print('  --- 摘要(content) ---')
    print('  ' + (ans.get('content') or '(空)')[:300])
    print('  --- 正文(answer) ---')
    print(content[:1600] if content else '  (空)')

    steps = ans.get('steps') or []
    if steps:
        print('  --- 步骤 (%d) ---' % len(steps))
        for s in steps[:8]:
            print('   ', json.dumps(s, ensure_ascii=False)[:200])
    ev = ans.get('evidence') or []
    if ev:
        print('  --- 证据 (%d 条) ---' % len(ev))
        for e in ev[:4]:
            print('   ', json.dumps(e, ensure_ascii=False)[:200])
    print()
