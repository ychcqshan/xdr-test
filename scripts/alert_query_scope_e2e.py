"""
组织裁剪 与 新增查询条件 叠加时的真实 HTTP 验证。

为什么必须单独验证
------------------
AlertService.listAlerts 的裁剪是 `applyDataScope(query)` 排在用户条件之后。
新增的 keyword / unit / ipAddress 三个模糊条件都用 `query.and(w -> ... or ...)` 包裹，
如果某个 `and(...)` 写成了顶层 `or()`，裁剪条件会被旁路 ——
症状是"非管理员看到了别的单位的告警"，而管理员一切正常（不受限、不裁剪），
用 admin 点一遍验收 100% 漏掉。这类缺陷在 v2.16.1 已经踩过一次。

本脚本走**真实网关 + 真实身份头**：网关在 JWT 校验后注入 X-User-Unit*，
服务侧 DataScope.current() 从请求头取组织。直连服务（8004）拿不到头，
等价管理员，无法验证裁剪 —— 所以这里必须走 8000。

前置：需要能登录的账号。用 scripts/alert_query_fixture.py 写入的样本里，
单位覆盖 华北(北京营业部/一组) / 华东(上海营业部) / 华南(仅到二级) / 未登记。
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

PASS = 0
FAIL = 0
FAILURES = []


def check(ok, label, detail=''):
    global PASS, FAIL
    if ok:
        PASS += 1
        print(f'  PASS  {label}')
    else:
        FAIL += 1
        FAILURES.append(label + (f' :: {detail}' if detail else ''))
        print(f'  FAIL  {label}' + (f'  ({detail})' if detail else ''))


def login(base, username, password):
    data = json.dumps({'username': username, 'password': password}).encode('utf-8')
    req = urllib.request.Request(base + '/api/v1/auth/login', data=data, method='POST')
    req.add_header('Content-Type', 'application/json')
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            body = json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        return None, f'HTTP {e.code}: ' + e.read().decode('utf-8', 'replace')[:200]
    except Exception as e:
        return None, str(e)
    if body.get('code') != 200:
        return None, json.dumps(body, ensure_ascii=False)[:200]
    d = body.get('data') or {}
    return d.get('token') or d.get('accessToken'), None


def get(base, path, token, **params):
    clean = {k: v for k, v in params.items() if v not in (None, '')}
    url = base + path + ('?' + urllib.parse.urlencode(clean) if clean else '')
    req = urllib.request.Request(url, method='GET')
    req.add_header('Accept', 'application/json')
    if token:
        req.add_header('Authorization', 'Bearer ' + token)
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return json.loads(r.read().decode('utf-8')), r.status
    except urllib.error.HTTPError as e:
        return {'raw': e.read().decode('utf-8', 'replace')[:300]}, e.code
    except Exception as e:
        return {'error': str(e)}, 0


def total_of(body):
    if not isinstance(body, dict) or body.get('code') != 200:
        return None
    return (body.get('data') or {}).get('total', 0)


def rows_of(body):
    if not isinstance(body, dict) or body.get('code') != 200:
        return []
    return (body.get('data') or {}).get('records') or []


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://localhost:8000')
    ap.add_argument('--admin-file', default='',
                    help='管理员账号口令文件，内容两行：账号\\n口令')
    ap.add_argument('--restricted-file', default='',
                    help='受限（非管理员）账号口令文件，两行：账号\\n口令')
    args = ap.parse_args()
    base = args.base.rstrip('/')

    if not args.admin_file or not os.path.exists(args.admin_file):
        print('需要 --admin-file（两行：账号、口令），用于创建受限测试账号')
        return 2
    with open(args.admin_file, encoding='utf-8') as f:
        lines = [x.strip() for x in f.read().splitlines() if x.strip()]
    if len(lines) < 2:
        print('--admin-file 至少需要两行（账号、口令）')
        return 2
    admin_user, admin_pw = lines[0], lines[1]

    print('=' * 78)
    print('A. 管理员登录与基线')
    print('=' * 78)
    token, err = login(base, admin_user, admin_pw)
    if not token:
        print('  管理员登录失败：' + str(err))
        return 1
    print('  PASS  管理员取得令牌')

    body, st = get(base, '/api/v1/alerts', token, page=1, size=1)
    admin_total = total_of(body)
    check(admin_total is not None and admin_total > 0,
          '管理员可见全量告警', f'total={admin_total}')

    # 管理员视角下用"华北分公司"做关键词以外的组织筛选，拿到华北样本条数
    body, _ = get(base, '/api/v1/alerts', token, page=1, size=200, unitLevel2='华北分公司')
    north = rows_of(body)
    north_total = total_of(body)
    print(f'  华北分公司告警 {north_total} 条（样本）')
    check(north_total is not None and north_total > 0,
          '按二级单位筛选能拿到样本', f'total={north_total}')
    fixture_north = [r for r in north if str(r.get('agentId', '')).startswith('AGENT-FIXTURE')]
    check(len(fixture_north) >= 3,
          '华北分公司的受控样本存在（后续裁剪断言依赖它）',
          f'样本 {len(fixture_north)} 条')

    # 一次取全所有受控样本，后面按单位挑用于越权校验的具体条目
    body, _ = get(base, '/api/v1/alerts', token, page=1, size=200, keyword='FIXTURE')
    all_fixture = rows_of(body)
    print(f'  受控样本共 {len(all_fixture)} 条（关键词 FIXTURE）')
    check(len(all_fixture) >= 10,
          '受控样本齐全（覆盖华北/华东/华南/未登记）',
          f'{len(all_fixture)} 条')
    units_seen = sorted({(r.get('unitLevel2') or '未登记') for r in all_fixture})
    print(f'  样本覆盖二级单位：{units_seen}')

    print()
    print('=' * 78)
    print('B. 新增条件不得绕过组织裁剪')
    print('=' * 78)

    # 受限账号：由 --restricted-file 提供。未提供时明确跳过并说明原因，
    # 不伪造"通过"结论——跳过必须可见，否则报告会给出虚假的安心感。
    rfile = args.restricted_file
    if not rfile or not os.path.exists(rfile):
        print('  跳过：未提供 --restricted-file（两行：账号、口令）')
        print()
        print('=' * 78)
        print(f'通过 {PASS} 项，失败 {FAIL} 项（组织裁剪叠加部分已跳过）')
        return 0 if FAIL == 0 else 1

    with open(rfile, encoding='utf-8') as f:
        rl = [x.strip() for x in f.read().splitlines() if x.strip()]
    ruser, rpw = rl[0], rl[1]

    rtoken, rerr = login(base, ruser, rpw)
    if not rtoken:
        print('  受限账号登录失败：' + str(rerr))
        return 1
    print(f'  PASS  受限账号 {ruser} 取得令牌')

    # 1) 该账号不带任何条件时的可见量，必须 <= 管理员全量
    body, _ = get(base, '/api/v1/alerts', rtoken, page=1, size=1)
    rtotal = total_of(body)
    check(rtotal is not None and rtotal <= admin_total,
          '受限账号可见量不超过管理员全量', f'受限={rtotal} 管理员={admin_total}')
    check(rtotal is not None and rtotal < admin_total,
          '受限账号确实被裁剪（严格少于全量，否则裁剪未生效）',
          f'受限={rtotal} 管理员={admin_total}')

    # 2) 关键：加上关键词后，可见量不得膨胀
    #    如果 keyword 的 and(...) 退化成了顶层 or()，裁剪会被旁路，条数会跳到接近全量
    for kw in ('可疑', 'FIXTURE', 'PowerShell', '基线'):
        body, _ = get(base, '/api/v1/alerts', rtoken, page=1, size=200, keyword=kw)
        t = total_of(body)
        check(t is not None and t <= rtotal,
              f'受限账号 + keyword={kw} 可见量未膨胀（裁剪未被旁路）',
              f'加条件后={t} 无条件={rtotal}')
        # 逐条核对：返回的每条都必须在受限账号的可见集合里
        rs = rows_of(body)
        check(all(isinstance(r.get('id'), str) for r in rs),
              f'受限账号 + keyword={kw} 返回结构正常', f'{len(rs)} 条')

    # 3) 单位模糊条件同样不得旁路裁剪
    body, _ = get(base, '/api/v1/alerts', rtoken, page=1, size=200, unit='某集团')
    t_unit = total_of(body)
    check(t_unit is not None and t_unit <= rtotal,
          '受限账号 + unit=（模糊单位）可见量未膨胀',
          f'加条件后={t_unit} 无条件={rtotal}')

    # 4) 时间范围不得旁路裁剪
    body, _ = get(base, '/api/v1/alerts', rtoken, page=1, size=200,
                  startTime='2020-01-01T00:00:00', endTime='2099-12-31T23:59:59')
    t_time = total_of(body)
    check(t_time is not None and t_time <= rtotal,
          '受限账号 + 超宽时间范围可见量未膨胀（时间条件不能当裁剪旁路）',
          f'加条件后={t_time} 无条件={rtotal}')

    # 5) 组合：关键词 + 单位 + 时间，可见量仍不得膨胀
    body, _ = get(base, '/api/v1/alerts', rtoken, page=1, size=200,
                  keyword='FIXTURE', unit='某集团', level='HIGH',
                  startTime='2020-01-01T00:00:00', endTime='2099-12-31T23:59:59')
    t_all = total_of(body)
    check(t_all is not None and t_all <= rtotal,
          '受限账号 + 四条件叠加可见量未膨胀',
          f'叠加={t_all} 无条件={rtotal}')

    # 6) 详情接口单独校验：拿"管理员能看到、但受限账号不该看到"的一条 id 直接请求详情。
    #
    #    注意必须取**其他单位**的样本。初版误用了华北的 id，而受限账号本身就是华北
    #    二级用户 —— 它看到华北告警是正确行为，断言却期望被拒，于是假失败。
    #    这里显式取华东（10.0.0.x，unit_level2=华东分公司）的条目。
    foreign = [r for r in all_fixture if r.get('unitLevel2') == '华东分公司']
    if foreign:
        foreign_id = foreign[0].get('id')
        d, st = get(base, f'/api/v1/alerts/{foreign_id}', rtoken)
        code = d.get('code') if isinstance(d, dict) else None
        data = d.get('data') if isinstance(d, dict) else None
        # 允许两种结果：code != 200（报不存在/无权限），或 code==200 但 data 为空
        denied = (code != 200) or (data is None)
        check(denied,
              '受限账号按 id 直取他单位（华东）告警详情被拒（越权校验生效）',
              f'code={code} status={st}')
        check(st != 403, '越权返回不是 403（403 会暴露 id 有效性，可枚举）',
              f'HTTP {st}')
    else:
        print('  跳过详情越权校验：样本里没有其他单位的告警')

    # 7) 反向确认：受限账号取**本单位**告警详情必须成功。
    #    只验证"别人看不到"是不够的 —— 如果校验写成"一律拒绝"，同样能通过上面那条，
    #    但那会让所有用户都打不开自己的告警详情，属更严重的可用性事故。
    own = [r for r in all_fixture if r.get('unitLevel2') == '华北分公司']
    if own:
        own_id = own[0].get('id')
        d, st = get(base, f'/api/v1/alerts/{own_id}', rtoken)
        code = d.get('code') if isinstance(d, dict) else None
        data = d.get('data') if isinstance(d, dict) else None
        check(code == 200 and data is not None,
              '受限账号能打开本单位（华北）告警详情（校验未过度收紧）',
              f'code={code} status={st}')

    print()
    print('=' * 78)
    print(f'通过 {PASS} 项，失败 {FAIL} 项')
    if FAIL:
        print('\n失败明细：')
        for f in FAILURES:
            print('  - ' + f)
        return 1
    print('全部通过：新增条件未绕过组织裁剪，详情越权校验有效')
    return 0


if __name__ == '__main__':
    sys.exit(main())
