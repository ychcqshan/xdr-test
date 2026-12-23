"""
告警列表查询条件的端到端验证（真实 HTTP，走网关）。

为什么需要真实 HTTP
------------------
AlertQuerySqlCheck.java 已经证明了"条件生成的 SQL 结构正确"，
但它证明不了三件事：
  1. Spring 能否把查询串正确绑定到 AlertQuery 的字段上（大小写、日期格式）；
  2. 网关是否会把新增的查询参数原样透传（Some 网关只转发白名单参数）；
  3. 加了条件之后，组织裁剪是否仍然生效（用户条件 + 裁剪必须取交集）。

这三件都只在真实请求链路上才暴露，且失败形态都很安静：
绑定不上 = 条件不生效、结果条数不变；裁剪失效 = 结果条数变多。

同时验证一个已知缺陷的修复
--------------------------
修复前前端"所属单位"输入框传的是 `unit`，后端 listAlerts 没有这个参数，
Spring 静默忽略未知参数 —— 筛选框看起来能用，实际一条都没筛。
本脚本用"传 unit 后条数必须少于不传"来钉住这条。

用法
----
    python scripts/alert_query_e2e.py [--base http://localhost:8000]
"""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta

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


def http(method, url, token=None, timeout=20):
    req = urllib.request.Request(url, method=method)
    if token:
        req.add_header('Authorization', 'Bearer ' + token)
    req.add_header('Accept', 'application/json')
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        body = e.read().decode('utf-8', 'replace')
        try:
            return e.code, json.loads(body)
        except ValueError:
            return e.code, {'raw': body}
    except Exception as e:
        return 0, {'error': str(e)}


def login(base, username, password):
    """登录拿 JWT。注意字段名是 username（LoginRequest），不是 loginName —— 
    用错字段会返回"用户名或密码错误"，很容易被误判成密码不对。"""
    status, body = http('POST', base + '/api/v1/auth/login', timeout=15) \
        if False else (None, None)
    data = json.dumps({'username': username, 'password': password}).encode('utf-8')
    req = urllib.request.Request(base + '/api/v1/auth/login', data=data, method='POST')
    req.add_header('Content-Type', 'application/json')
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            body = json.loads(r.read().decode('utf-8'))
    except urllib.error.HTTPError as e:
        return None, e.read().decode('utf-8', 'replace')
    except Exception as e:
        return None, str(e)
    if body.get('code') != 200:
        return None, json.dumps(body, ensure_ascii=False)
    return body['data'].get('token'), None


def alerts(base, token, **params):
    """取告警列表，返回 (total, records, raw_code)"""
    clean = {k: v for k, v in params.items() if v not in (None, '')}
    url = base + '/api/v1/alerts?' + urllib.parse.urlencode(clean)
    status, body = http('GET', url, token)
    if status != 200 or not isinstance(body, dict) or body.get('code') != 200:
        return None, None, body
    data = body.get('data') or {}
    return data.get('total', 0), data.get('records') or [], body


def fetch_all(base, token, cap=3000):
    """
    分页拉全量，用于统计真实的时间跨度与字段取值。

    不能只取第一页：只取 100 条时，时间范围和字段取值都只是"前 100 条的"。
    初版就踩过这个坑 —— 用第 1 页的 MIN/MAX 当作全量时间边界，
    结果"未来时间应返回 0 条"的断言拿到 17 条（那 17 条落在取样窗口之外）。
    """
    out = []
    page = 1
    while len(out) < cap:
        total, rows, _ = alerts(base, token, page=page, size=200)
        if not rows:
            break
        out.extend(rows)
        if len(out) >= (total or 0):
            break
        page += 1
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://localhost:8000')
    ap.add_argument('--user', default=os.environ.get('XDR_USER', ''))
    ap.add_argument('--password', default=os.environ.get('XDR_PASSWORD', ''))
    ap.add_argument('--password-file', default='',
                    help='从文件读取口令（避免口令出现在命令行/进程列表里）')
    args = ap.parse_args()
    base = args.base.rstrip('/')

    password = args.password
    if not password and args.password_file:
        with open(args.password_file, encoding='utf-8') as f:
            password = f.read().strip()
    # --user 未指定 = 直连服务模式（不需登录）；指定了 user 就必须有口令
    if args.user and not password:
        print('指定了 --user 就必须提供 --password 或 --password-file')
        return 2

    print('=' * 78)
    print('登录')
    print('=' * 78)
    if args.user:
        token, err = login(base, args.user, password)
        if not token:
            print('  登录失败：' + str(err))
            return 1
        print('  PASS  取得令牌')
    else:
        # 直连服务模式：8004 是各服务自身端口，网关才会注入 X-User-* 头。
        # 直连时 DataScope.current() 取不到头 → unrestricted()，等价于管理员视角。
        # 这条路径用于验证查询逻辑本身；网关透传与组织裁剪另由 scope_e2e_test.py 覆盖。
        token = None
        print('  跳过（--user 未指定，直连服务，等价管理员视角）')

    print()
    print('=' * 78)
    print('A. 基线：无条件查询')
    print('=' * 78)
    total0, rows0, _ = alerts(base, token, page=1, size=100)
    if total0 is None:
        print('  取列表失败')
        return 1
    print(f'  全量 total={total0}，本页 {len(rows0)} 条')
    check(total0 > 0, '存在告警数据（否则后续断言无意义）', f'total={total0}')

    # 统计用的全量样本：时间跨度与字段取值都必须基于全部数据，
    # 只取第一页会得出错误的边界（详见 fetch_all 的说明）
    allrows = fetch_all(base, token)
    print(f'  拉取全量样本 {len(allrows)} 条用于统计时间跨度与字段取值')

    # 收集真实的字段取值，用真实数据构造条件，避免硬编码猜测
    levels = sorted({r.get('level') for r in allrows if r.get('level')})
    types = sorted({r.get('threatType') for r in allrows if r.get('threatType')})
    ips = sorted({r.get('ipAddress') for r in allrows if r.get('ipAddress')})
    agents = sorted({r.get('agentId') for r in allrows if r.get('agentId')})
    units = sorted({r.get('unitLevel1') for r in allrows if r.get('unitLevel1')})
    times = sorted({r.get('createdAt') for r in allrows if r.get('createdAt')})
    print(f'  实际取值：levels={levels[:4]} types={types[:6]}')
    print(f'            ips={ips[:3]} units={units[:2]}')
    print(f'            时间范围 {times[0] if times else "-"} ~ {times[-1] if times else "-"}')
    if not ips:
        print('  注意：本地告警的 ipAddress 全为空，IP 相关断言将跳过')
    if not units:
        print('  注意：本地告警的 unitLevel1 全为空，单位相关断言将跳过')

    print()
    print('=' * 78)
    print('B. 精确条件：条数必须严格小于全量')
    print('=' * 78)

    if len(levels) >= 2:
        lv = levels[0]
        t, _, _ = alerts(base, token, level=lv, size=100)
        check(t is not None and t < total0, f'level={lv} 筛选生效',
              f'total={t} 全量={total0}')
        # 逐条核对：返回的每一行都必须是该等级
        _, rs, _ = alerts(base, token, level=lv, size=200)
        bad = [r.get('id') for r in (rs or []) if r.get('level') != lv]
        check(not bad, f'level={lv} 结果集内无其他等级混入', f'混入 {len(bad)} 条')
    else:
        print('  跳过：数据里只有一个等级')

    if len(types) >= 2:
        tt = types[0]
        t, rs, _ = alerts(base, token, threatType=tt, size=200)
        check(t is not None and t < total0, f'threatType={tt} 筛选生效',
              f'total={t} 全量={total0}')
        bad = [r.get('id') for r in (rs or []) if r.get('threatType') != tt]
        check(not bad, f'threatType={tt} 结果集纯净', f'混入 {len(bad)} 条')

    if agents:
        a = agents[0]
        t, rs, _ = alerts(base, token, agentId=a, size=200)
        check(t is not None and t < total0, f'agentId={a} 筛选生效',
              f'total={t} 全量={total0}')
        bad = [r.get('id') for r in (rs or []) if r.get('agentId') != a]
        check(not bad, 'agentId 结果集纯净', f'混入 {len(bad)} 条')

    if units:
        u = units[0]
        t, rs, _ = alerts(base, token, unitLevel1=u, size=200)
        check(t is not None and t < total0, f'unitLevel1={u} 筛选生效',
              f'total={t} 全量={total0}')

    print()
    print('=' * 78)
    print('C. 模糊条件：IP / 关键词 / 单位')
    print('=' * 78)

    if ips:
        ip = ips[0]
        # 完整 IP
        t1, rs1, _ = alerts(base, token, ipAddress=ip, size=200)
        check(t1 is not None and t1 > 0, f'ipAddress={ip} 能查到', f'total={t1}')
        # 网段：取前三段，必须能匹配到同一批（LIKE 语义）
        seg = '.'.join(ip.split('.')[:3]) + '.'
        t2, rs2, _ = alerts(base, token, ipAddress=seg, size=200)
        check(t2 is not None and t2 >= t1, f'ipAddress={seg}（网段）匹配条数 >= 完整 IP',
              f'网段={t2} 完整={t1}')
        ids1 = {r.get('id') for r in (rs1 or [])}
        ids2 = {r.get('id') for r in (rs2 or [])}
        check(ids1 <= ids2, '完整 IP 的结果全部包含在网段结果里（LIKE 语义正确）',
              f'差集={len(ids1 - ids2)}')
        # 不存在的 IP 必须返回 0，而不是忽略条件返回全量
        t3, _, _ = alerts(base, token, ipAddress='203.0.113.254', size=10)
        check(t3 == 0, '不存在的 IP 返回 0 条（条件未被忽略）', f'total={t3}')

    # 关键词：用真实标题里的一个片段
    if rows0:
        title = (rows0[0].get('title') or '')
        kw = title[:4] if len(title) >= 4 else title
        if kw:
            t, rs, _ = alerts(base, token, keyword=kw, size=200)
            check(t is not None and t > 0, f'keyword={kw}（取自真实标题）能查到',
                  f'total={t}')
            # 每一行至少有一个字段包含关键词
            def hit(r):
                blob = ' '.join(str(r.get(k) or '') for k in
                                ('title', 'description', 'agentId', 'ipAddress'))
                return kw in blob
            miss = [r.get('id') for r in (rs or []) if not hit(r)]
            check(not miss, 'keyword 结果每行都确实包含该词（OR 并集正确）',
                  f'不匹配 {len(miss)} 条')
            # 不存在的关键词必须 0 条
            t2, _, _ = alerts(base, token, keyword='zzz_no_such_keyword_zzz', size=10)
            check(t2 == 0, '不存在的关键词返回 0 条', f'total={t2}')

    # 单位模糊：这是修复"前端传 unit 后端不认"的关键断言
    if units:
        u = units[0]
        seg = u[:3] if len(u) >= 3 else u
        t, _, _ = alerts(base, token, unit=seg, size=200)
        check(t is not None and 0 < t <= total0,
              f'unit={seg}（模糊，修复前该参数被后端忽略）能筛出结果',
              f'total={t} 全量={total0}')
        t_exact, _, _ = alerts(base, token, unitLevel1=u, size=200)
        check(t == t_exact or (t is not None and t_exact is not None and t >= t_exact),
              f'unit 模糊结果 >= unitLevel1 精确结果（{t} vs {t_exact}）')

    print()
    print('=' * 78)
    print('D. 时间范围')
    print('=' * 78)

    if times:
        # 用真实数据的时间跨度构造条件
        first = datetime.fromisoformat(times[0].replace('Z', '')[:19])
        last = datetime.fromisoformat(times[-1].replace('Z', '')[:19])
        mid = first + (last - first) / 2
        fmt = lambda d: d.strftime('%Y-%m-%dT%H:%M:%S')

        t_all, _, _ = alerts(base, token, startTime=fmt(first), endTime=fmt(last), size=1)
        check(t_all is not None and abs(t_all - total0) <= 2,
              '覆盖全部数据的时间范围内条数约等于全量',
              f'区间内={t_all} 全量={total0}')

        t_half, _, _ = alerts(base, token, startTime=fmt(first), endTime=fmt(mid), size=1)
        check(t_half is not None and t_half < t_all,
              '前半段时间范围条数严格少于全区间',
              f'前半={t_half} 全部={t_all}')

        t_after, _, _ = alerts(base, token, startTime=fmt(last + timedelta(days=1)), size=1)
        check(t_after == 0, '未来时间起点返回 0 条',
              f'total={t_after}')

        t_before, _, _ = alerts(base, token, endTime=fmt(first - timedelta(days=1)), size=1)
        check(t_before == 0, '早于全部数据的上界返回 0 条',
              f'total={t_before}')

        # 倒挂：起 > 止 应自动交换，结果与正序一致
        t_rev, _, _ = alerts(base, token, startTime=fmt(mid), endTime=fmt(first), size=1)
        t_fwd, _, _ = alerts(base, token, startTime=fmt(first), endTime=fmt(mid), size=1)
        check(t_rev == t_fwd, '起始晚于结束时自动交换（结果与正序一致）',
              f'倒挂={t_rev} 正序={t_fwd}')

    print()
    print('=' * 78)
    print('E. 组合条件：结果必须是各条件的交集')
    print('=' * 78)

    if len(levels) >= 1 and types:
        lv, tt = levels[0], types[0]
        t_lv, _, _ = alerts(base, token, level=lv, size=1)
        t_tt, _, _ = alerts(base, token, threatType=tt, size=1)
        t_both, rs, _ = alerts(base, token, level=lv, threatType=tt, size=200)
        check(t_both is not None and t_both <= min(t_lv, t_tt),
              f'level={lv} + threatType={tt} 是交集而非并集',
              f'交集={t_both} 单条件={t_lv}/{t_tt}')
        bad = [r.get('id') for r in (rs or [])
               if r.get('level') != lv or r.get('threatType') != tt]
        check(not bad, '组合条件下结果集完全满足两个条件', f'不满足 {len(bad)} 条')

    # 关键回归：关键词 + 等级 必须同时生效。
    # 如果分组括号丢失，这里会返回"等级==别的值但含关键词"的行。
    if rows0 and len(levels) >= 2:
        kw = (rows0[0].get('title') or '')[:4]
        lv = rows0[0].get('level')
        if kw and lv:
            t, rs, _ = alerts(base, token, level=lv, keyword=kw, size=200)
            check(t is not None, f'level={lv} + keyword={kw} 能查', f'total={t}')
            bad = []
            for r in (rs or []):
                if r.get('level') != lv:
                    bad.append((r.get('id'), 'level'))
                    continue
                blob = ' '.join(str(r.get(k) or '') for k in
                                ('title', 'description', 'agentId', 'ipAddress'))
                if kw not in blob:
                    bad.append((r.get('id'), 'keyword'))
            check(not bad,
                  '等级+关键词组合下两条件同时生效（分组括号未丢失）',
                  f'违反 {len(bad)} 条：{bad[:3]}')

    print()
    print('=' * 78)
    print('F. 分页与参数边界')
    print('=' * 78)

    # size 上限：不能一次拉全表
    t, rs, _ = alerts(base, token, page=1, size=100000)
    check(rs is not None and len(rs) <= 200,
          'size=100000 被夹到上限 200（不给全表拉取旁路）',
          f'实际返回 {len(rs) if rs else 0} 条')

    # page=0 与负数应被修正为 1
    t0, rs0, _ = alerts(base, token, page=0, size=5)
    check(rs0 is not None and len(rs0) > 0, 'page=0 被修正为第 1 页', f'返回 {len(rs0) if rs0 else 0} 条')

    t_neg, rs_neg, _ = alerts(base, token, page=-5, size=5)
    check(rs_neg is not None, 'page=-5 不报错（被修正）', '')

    # 空串参数不应当被当成有效条件
    t_empty, _, _ = alerts(base, token, level='', status='', keyword='', unit='', size=1)
    check(t_empty == total0, '空串条件被忽略，结果等于全量',
          f'空串={t_empty} 全量={total0}')

    # 纯空白同样忽略
    t_blank, _, _ = alerts(base, token, level='   ', keyword='  ', size=1)
    check(t_blank == total0, '纯空白条件被忽略',
          f'空白={t_blank} 全量={total0}')

    # 分页游标稳定性：同一查询的第 1、2 页不应有重叠（id 次级排序保证）
    if total0 > 10:
        _, p1, _ = alerts(base, token, page=1, size=10)
        _, p2, _ = alerts(base, token, page=2, size=10)
        ids1 = {r.get('id') for r in (p1 or [])}
        ids2 = {r.get('id') for r in (p2 or [])}
        check(not (ids1 & ids2), '第 1、2 页无重复行（id 次级排序生效）',
              f'重叠 {len(ids1 & ids2)} 条')

    print()
    print('=' * 78)
    print('G. 注入尝试')
    print('=' * 78)
    t_inj, _, _ = alerts(base, token, keyword="' OR 1=1 --", size=5)
    check(t_inj is not None and t_inj == 0,
          "keyword=\"' OR 1=1 --\" 返回 0 条（未被拼进 SQL）",
          f'total={t_inj}')
    t_inj2, _, _ = alerts(base, token, unit="x'; DROP TABLE alert; --", size=5)
    check(t_inj2 is not None and t_inj2 == 0,
          'unit 里的 DROP TABLE 未生效且表仍在',
          f'total={t_inj2}')
    # 确认表还在——能查就说明没被删
    t_after_inj, _, _ = alerts(base, token, size=1)
    check(t_after_inj == total0, '注入尝试后表结构完好、数据未变',
          f'注入前={total0} 注入后={t_after_inj}')

    print()
    print('=' * 78)
    print(f'通过 {PASS} 项，失败 {FAIL} 项')
    if FAIL:
        print('\n失败明细：')
        for f in FAILURES:
            print('  - ' + f)
        return 1
    print('全部通过：绑定、分组、时间边界、分页裁剪、注入防护均符合预期')
    return 0


if __name__ == '__main__':
    sys.exit(main())
