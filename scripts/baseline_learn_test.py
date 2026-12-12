#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
基线学习链路自测（v2.11.0 边收边学）

验证要点：
1. 发起学习后，Agent 上报的快照被累积为样本，而不是直接判偏差；
2. 完结后按出现率成稿：常驻项进基线，只出现过一轮的临时项被过滤；
3. 接口返回真实统计（rounds / sampled / kept / reason），不再是 200 + 空。

用法：
    python scripts/baseline_learn_test.py --agent AGENT-xxxx
    python scripts/baseline_learn_test.py              # 自动取第一台在线终端
"""
import argparse
import datetime as dt
import json
import sys
import urllib.error
import urllib.parse
import urllib.request

BASE = 'http://127.0.0.1:8003'
ASSET = 'http://127.0.0.1:8002'

passed = 0
failed = 0


def check(name, cond, extra=''):
    global passed, failed
    if cond:
        passed += 1
        print('  PASS  %s' % name)
    else:
        failed += 1
        print('  FAIL  %s %s' % (name, extra))


def call(method, url, body=None, timeout=60):
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body).encode('utf-8')
        headers['Content-Type'] = 'application/json'
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        raw = e.read().decode('utf-8', 'ignore')
        try:
            return json.loads(raw)
        except ValueError:
            return {'code': e.code, 'message': raw[:200]}
    except Exception as e:  # 连接失败等
        return {'code': -1, 'message': str(e)}


def pick_agent():
    res = call('GET', ASSET + '/api/v1/assets?page=1&size=50')
    records = (res.get('data') or {}).get('records') or []
    for r in records:
        if r.get('status') == 'ONLINE':
            return r.get('agentId')
    if records:
        return records[0].get('agentId')
    return None


def load_processes(agent_id):
    """从资产历史里取该终端见过的进程，按 name|path 去重"""
    now = dt.datetime.now()
    start = (now - dt.timedelta(days=7)).strftime('%Y-%m-%dT%H:%M:%S')
    end = (now + dt.timedelta(days=1)).strftime('%Y-%m-%dT%H:%M:%S')
    qs = urllib.parse.urlencode({'assetType': 'PROCESS', 'startTime': start, 'endTime': end})
    res = call('GET', '%s/api/v1/assets/%s/history?%s' % (ASSET, agent_id, qs))
    rows = res.get('data') or []

    seen = {}
    for row in rows:
        raw = row.get('assetData')
        if not raw:
            continue
        try:
            data = json.loads(raw)
        except (TypeError, ValueError):
            continue
        name = str(data.get('name') or '')
        if not name:
            continue
        key = '%s|%s' % (name, data.get('path') or '')
        if key not in seen:
            seen[key] = {'name': name, 'path': data.get('path') or '', 'pid': data.get('pid')}
    return list(seen.values())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--agent', default='')
    args = ap.parse_args()

    print('=== 基线学习链路自测 ===')
    agent = args.agent or pick_agent()
    if not agent:
        print('没有可用终端，先确认探针已上报')
        return 1
    print('目标终端: %s' % agent)

    items = load_processes(agent)
    print('资产历史中该终端的进程: %d 项' % len(items))
    check('资产历史能取到进程（>=50）', len(items) >= 50, '实际 %d' % len(items))
    if len(items) < 50:
        print('数据不足，无法验证学习效果')
        return 1

    # 清掉可能残留的学习中状态，保证从干净状态开始。
    # 完结失败时后端会把状态复位（INACTIVE/ACTIVE），所以这里调一次就够。
    cur = call('GET', '%s/api/v1/baselines/%s/PROCESS' % (BASE, agent))
    if (cur.get('data') or {}).get('status') == 'LEARNING':
        call('POST', '%s/api/v1/baselines/%s/PROCESS/learn/complete' % (BASE, agent))

    # 1) 发起学习
    res = call('POST', '%s/api/v1/baselines/%s/PROCESS/learn?durationHours=1' % (BASE, agent))
    check('发起学习返回 200（学习态可重新发起）', res.get('code') == 200, str(res.get('message'))[:120])
    check('状态为 LEARNING', (res.get('data') or {}).get('status') == 'LEARNING')
    check('重新开始时采样轮次归零', ((res.get('data') or {}).get('sampleRounds') or 0) == 0)

    # 2) 三轮快照：两轮含临时进程 A，一轮含临时进程 B
    temp_a = {'name': 'xdr-temp-a.exe', 'path': 'C:\\temp\\a.exe', 'pid': 9001}
    temp_b = {'name': 'xdr-temp-b.exe', 'path': 'C:\\temp\\b.exe', 'pid': 9002}

    round1 = items + [temp_a]
    round2 = items + [temp_a]
    round3 = items + [temp_b]

    for idx, snapshot in enumerate([round1, round2, round3], start=1):
        r = call('POST', '%s/api/v1/baselines/snapshot/%s/PROCESS' % (BASE, agent), snapshot)
        d = r.get('data') or {}
        # 探针若同时在线上报，轮次会多于脚本发的次数，所以判断"至少到第几轮"
        check('第 %d 轮上报进入学习态且轮次递增' % idx,
              d.get('status') == 'LEARNING' and (d.get('rounds') or 0) >= idx,
              'status=%s rounds=%s' % (d.get('status'), d.get('rounds')))
        check('第 %d 轮不做比对（totalDiff=0）' % idx, (d.get('totalDiff') or 0) == 0)

    # 3) 学习进度接口
    prog = (call('GET', '%s/api/v1/baselines/%s/PROCESS/learning' % (BASE, agent)).get('data') or {})
    check('进度接口 learning=true', prog.get('learning') is True)
    check('进度接口 轮次 >= 3', (prog.get('rounds') or 0) >= 3, str(prog.get('rounds')))
    check('进度接口 采样项 >= 进程数', (prog.get('sampled') or 0) >= len(items),
          '%s vs %s' % (prog.get('sampled'), len(items)))

    # 4) 完结成稿
    fin = (call('POST', '%s/api/v1/baselines/%s/PROCESS/learn/complete' % (BASE, agent)).get('data') or {})
    check('完结返回 finished=true', fin.get('finished') is True, str(fin.get('reason')))
    check('完结返回轮次 >= 3', (fin.get('rounds') or 0) >= 3, str(fin.get('rounds')))
    check('成稿条数 >= 100（量级正确）', (fin.get('kept') or 0) >= 100,
          'kept=%s items=%s' % (fin.get('kept'), len(items)))
    check('状态转为待审核或已固化', fin.get('status') in ('PENDING_REVIEW', 'ACTIVE'), str(fin.get('status')))

    baseline = call('GET', '%s/api/v1/baselines/%s/PROCESS' % (BASE, agent)).get('data') or {}
    check('基线状态不再是 LEARNING', baseline.get('status') != 'LEARNING')
    check('基线版本 >= 1', (baseline.get('version') or 0) >= 1)

    # 5) 条目核对：出现率决定去留
    rows = call('GET', '%s/api/v1/baselines/%s/items' % (BASE, baseline.get('id'))).get('data') or []
    keys = [r.get('itemKey') or '' for r in rows]
    check('条目数 >= 进程数的 80%', len(rows) >= len(items) * 0.8, '%d vs %d' % (len(rows), len(items)))
    check('出现 2/3 轮的项进入基线（>=50% 阈值）',
          any(k.startswith('xdr-temp-a.exe') for k in keys))
    check('只出现 1/3 轮的项被过滤', not any(k.startswith('xdr-temp-b.exe') for k in keys))
    check('采集到的真实进程进入基线', any(k and not k.startswith('xdr-temp') for k in keys))

    # 6) 待审核的基线固化后应能正常比对
    if baseline.get('status') == 'PENDING_REVIEW':
        approved = call('POST', '%s/api/v1/baselines/%s/PROCESS/approve' % (BASE, agent))
        check('待审核基线可固化为生效',
              (approved.get('data') or {}).get('status') == 'ACTIVE',
              str(approved.get('message'))[:120])
        baseline = call('GET', '%s/api/v1/baselines/%s/PROCESS' % (BASE, agent)).get('data') or {}

    check('固化后基线状态为 ACTIVE', baseline.get('status') == 'ACTIVE', str(baseline.get('status')))

    # 用学习期内见过的那份快照比对：应无偏差（temp_a 已按 2/3 轮进入基线，用不含它的快照会报 1 条缺失）
    after = call('POST', '%s/api/v1/baselines/snapshot/%s/PROCESS' % (BASE, agent), round1).get('data') or {}
    check('固化后上报回到比对模式', after.get('status') == 'OK', str(after.get('status')))
    check('学习期内的标准快照比对无偏差', (after.get('totalDiff') or 0) == 0, 'totalDiff=%s' % after.get('totalDiff'))

    # 7) 多一个进程应被识别为新增（证明比对真的在工作，不是恒 0）
    extra = items + [{'name': 'xdr-drift-probe.exe', 'path': 'C:\\temp\\drift.exe', 'pid': 9100}]
    drift = call('POST', '%s/api/v1/baselines/snapshot/%s/PROCESS' % (BASE, agent), extra).get('data') or {}
    check('新进程被识别为新增偏差', (drift.get('added') or 0) >= 1, 'added=%s' % drift.get('added'))

    print('\n=== 结果: %d 通过, %d 失败 ===' % (passed, failed))
    return 0 if failed == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
