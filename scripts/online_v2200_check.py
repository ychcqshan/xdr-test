#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""线上 v2.20.x 上线测试（部署后立即跑）。

设计原则：
1. **直连业务容器 vs 走网关**分开测。直连验业务逻辑，走网关验路由与鉴权——
   两者失败原因完全不同，混在一起会让"路由没放行"看起来像"接口没实现"。
2. 事件明细必须与归并汇总**逐条对齐**（条数、归并键、排序），
   这正是本次上线的核心功能，不能只看"接口 200"。
3. 越权要**双向**验：他单位被拒 + 本单位可开。只验前者的话，
   "一律拒绝"这种更严重的事故会当成通过。
"""
import json
import re
import sys
import urllib.parse

sys.path.insert(0, r'E:\project\xdr-test-workbuddy\.archify\tools')
import remote  # noqa: E402

PASS = FAIL = 0
FAILURES = []
c = remote.connect()


def sh(cmd, sudo=True):
    code, out, err = remote.run(c, cmd, sudo=sudo)
    return out.strip(), err.strip(), code


def api_direct(container, port, path):
    """容器内直连业务服务，绕过网关。"""
    url = 'http://localhost:%d%s' % (port, path)
    out, err, code = sh("docker exec %s sh -c 'wget -qO- \"%s\"'" % (container, url))
    try:
        return json.loads(out)
    except Exception:
        # wget -qO- 遇到 4xx 会把 body 丢掉、只在 stderr 留一句
        # "server returned error: HTTP/1.1 400"，于是解析拿到 None。
        # 把状态码还原成结构化结果，否则"正确地拒绝了请求"会被读成"没有响应"。
        m = re.search(r'HTTP/1\.1\s+(\d{3})', out + ' ' + err)
        if m:
            return {'code': int(m.group(1)), '_from': 'wget-status'}
        return None


def http_status_direct(container, port, path):
    """直连业务服务取 HTTP 状态码（4xx 时 body 会丢，只能靠状态码判定）。"""
    url = 'http://localhost:%d%s' % (port, path)
    out, err, _ = sh("docker exec %s sh -c 'wget -S -qO- \"%s\" 2>&1 | head -1'" % (container, url))
    m = re.search(r'HTTP/1\.1\s+(\d{3})', out + ' ' + err)
    return int(m.group(1)) if m else None


def api_gateway(path, token=None):
    """经网关 8000（容器内发起），验证路由与鉴权链路。"""
    hdr = ' --header="Authorization: Bearer %s"' % token if token else ''
    out, err, code = sh("docker exec api-gateway sh -c 'wget -qO- --header=\"Accept: application/json\"%s \"http://localhost:8000%s\"'" % (hdr, path))
    try:
        return json.loads(out)
    except Exception:
        return None


def http_status_url(path):
    """取经网关访问的 HTTP 状态码（区分 401=已路由未鉴权 vs 404=未路由）。"""
    out, _, _ = sh("docker exec api-gateway sh -c 'wget -S -qO- \"http://localhost:8000%s\" 2>&1 | head -1'" % path)
    return out.strip()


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
    section('1. 容器与新代码')
    out, _, _ = sh("docker ps --format '{{.Names}}|{{.Status}}'")
    up = [l for l in out.splitlines() if '|Up' in l]
    check(len(up) >= 11, '11 个容器全部 Up', '实际 %d 个' % len(up))
    for n in ('threat-service', 'insight-service', 'api-gateway'):
        check(any(l.startswith(n + '|') for l in out.splitlines()), '%s 在运行' % n)

    out, _, _ = sh("docker exec threat-service sh -c 'cd /tmp && rm -rf gt && mkdir gt && cd gt && "
                   "unzip -o -q /app/app.jar \"BOOT-INF/classes/com/xdr/threat/service/AlertService.class\" && "
                   "strings BOOT-INF/classes/com/xdr/threat/service/AlertService.class | grep -c listGroupMembers'")
    check(out.strip() == '1', 'threat 容器内 class 含 listGroupMembers', '实际=%s' % out.strip())

    out, _, _ = sh("docker exec insight-service sh -c 'cd /tmp && rm -rf gt2 && mkdir gt2 && cd gt2 && "
                   "unzip -o -q /app/app.jar \"BOOT-INF/classes/com/xdr/insight/triage/TriageScanner.class\" "
                   "2>/dev/null && echo FOUND || echo MISSING'")
    check('FOUND' in out, 'insight 容器内含 triage 代码', '实际=%s' % out.strip())

    section('2. 迁移表已建且结构正确')
    out, _, _ = sh("docker exec xdr-mysql sh -c 'mysql -uroot -ppassword -N -e \""
                   "SELECT TABLE_SCHEMA,TABLE_NAME,COUNT(*) FROM information_schema.COLUMNS "
                   "WHERE (TABLE_SCHEMA=\\\"xdr_insight\\\" AND TABLE_NAME IN (\\\"triage_item\\\",\\\"triage_feedback\\\")) "
                   "OR (TABLE_SCHEMA=\\\"xdr_threat\\\" AND TABLE_NAME=\\\"detection\\\") "
                   "GROUP BY TABLE_SCHEMA,TABLE_NAME\"'")
    rows = {}
    for line in out.splitlines():
        p = line.split('\t')
        if len(p) == 3:
            rows[p[1]] = int(p[2])
    check(rows.get('triage_item') == 34, 'triage_item 34 列', str(rows.get('triage_item')))
    check(rows.get('triage_feedback') == 8, 'triage_feedback 8 列', str(rows.get('triage_feedback')))
    check(rows.get('detection') == 29, 'detection 29 列', str(rows.get('detection')))

    section('3. 新端点：部署前 404，现在必须 200')
    r = api_direct('threat-service', 8004, '/api/v1/alerts/groups/members?agentId=x&threatType=y&title=z&page=1&size=1')
    check(r is not None and r.get('code') == 200,
          '/alerts/groups/members 返回 200（部署前 404）', str(r)[:120])
    r = api_direct('threat-service', 8004, '/api/v1/detections?page=1&size=1')
    check(r is not None and r.get('code') == 200, '/detections 返回 200', str(r)[:100])
    r = api_direct('threat-service', 8004, '/api/v1/notifications/unread')
    ok = r is not None and r.get('code') == 200 and 'total' in (r.get('data') or {})
    check(ok, '/notifications/unread 返回统计', str(r)[:120])
    if ok:
        check((r['data'].get('total') or 0) >= 0, '未读统计为非负数', str(r['data']))

    section('4. 网关路由：必须是 401（已路由）而非 404（未路由）')
    st = http_status_url('/api/v1/detections')
    check('401' in st, '/detections 经网关返回 401（路由已放行）', st)
    check('404' not in st, '/detections 经网关不是 404', st)
    st = http_status_url('/api/v1/notifications')
    check('401' in st, '/notifications 经网关返回 401（路由已放行）', st)
    check('404' not in st, '/notifications 经网关不是 404', st)

    section('5. 事件明细与归并汇总必须逐条对齐（本次核心功能）')
    g = api_direct('threat-service', 8004, '/api/v1/alerts/groups?page=1&size=100')
    recs = (g or {}).get('data', {}).get('records') or []
    check(len(recs) > 0, '归并列表有数据', '%d 组' % len(recs))
    if recs:
        # 优先选「同键多标题」样本：若归并只按 agent+type 就会把不同 title 混在一起，
        # 选到只有一个标题的组，删掉 title 条件也不影响结果，断言会假绿。
        multi = {}
        for x in recs:
            multi.setdefault((x.get('agentId'), x.get('threatType')), []).append(x)
        ambiguous = [v for v in multi.values() if len(v) > 1]
        ev = max(ambiguous[0], key=lambda y: y.get('occurrences') or 0) if ambiguous \
            else max(recs, key=lambda y: y.get('occurrences') or 0)
        print('  选用事件：%s | 终端=%s 类型=%s 次数=%s'
              % (ev.get('title'), ev.get('agentId'), ev.get('threatType'), ev.get('occurrences')))
        if ambiguous:
            print('  （同键多标题：该 agent+type 下有 %d 个标题，可检出漏掉 title 条件的错误）'
                  % len(ambiguous[0]))

        qs = urllib.parse.urlencode({
            'agentId': ev['agentId'], 'threatType': ev['threatType'],
            'title': ev['title'], 'page': 1, 'size': 100})

        # 首次请求偶发拿到空体（容器/网关刚重启时首批请求可能撞上初始化），
        # 直接断言会把"偶发"误判成"明细接口坏了"。重试 3 次再判定，
        # 并且要求 total 是**非负整数**才算拿到有效响应。
        m = None
        md = {}
        for attempt in range(3):
            m = api_direct('threat-service', 8004, '/api/v1/alerts/groups/members?' + qs)
            md = (m or {}).get('data') or {}
            if isinstance(md.get('total'), int) and md['total'] >= 0:
                break
            print('  [retry %d] 明细接口未返回有效 total，稍后重试' % (attempt + 1))
            import time as _t
            _t.sleep(2)

        mtotal = md.get('total', -1)
        mrows = md.get('records') or []
        check(mtotal == ev.get('occurrences'), '明细条数 == 归并显示的出现次数',
              '归并=%s 明细total=%s' % (ev.get('occurrences'), mtotal))
        check(0 < len(mrows) <= mtotal if mtotal > 0 else len(mrows) == 0,
              '首屏返回条数与 total 自洽', 'rows=%d total=%s' % (len(mrows), mtotal))
        bad = [x for x in mrows
               if x.get('agentId') != ev['agentId'] or x.get('threatType') != ev['threatType']
               or x.get('title') != ev['title']]
        check(len(bad) == 0, '明细全部属于同一归并键（agent+type+title）', str(bad[:1]))
        ts = [x.get('createdAt') or '' for x in mrows]
        check(ts == sorted(ts, reverse=True), '明细按发现时间倒序', str(ts[:3]))
        if mrows and ev.get('lastSeen'):
            check(mrows[0].get('createdAt') == ev.get('lastSeen'),
                  '明细首条 == 归并的最近出现时间',
                  '%s vs %s' % (mrows[0].get('createdAt'), ev.get('lastSeen')))

    # 缺归并键必须拒绝，不能放宽成整台终端。
    # 服务端返回 400 且有用例体，但 wget 遇 4xx 会丢 body，
    # 所以这里必须用状态码判定，不能用 JSON 的 code 字段。
    st_missing = http_status_direct('threat-service', 8004, '/api/v1/alerts/groups/members?page=1&size=1')
    check(st_missing is not None and 400 <= st_missing < 500,
          '缺少归并键时拒绝返回（4xx，不放宽成整台终端）',
          'HTTP %s' % st_missing)

    section('6. 告警列表基础能力未被带坏')
    r = api_direct('threat-service', 8004, '/api/v1/alerts?page=1&size=5')
    t_all = ((r or {}).get('data') or {}).get('total', -1)
    check(t_all > 0, '告警列表有数据', 'total=%s' % t_all)
    r2 = api_direct('threat-service', 8004, '/api/v1/alerts?page=1&size=1&size=100000')
    t2 = ((r2 or {}).get('data') or {}).get('total', -2)
    check(t2 == t_all, '超大 size 不影响 total（分页裁剪正常）', '%s vs %s' % (t2, t_all))
    r3 = api_direct('threat-service', 8004, '/api/v1/alerts?page=1&size=1&ipAddress=203.0.113.199')
    t3 = ((r3 or {}).get('data') or {}).get('total', -1)
    check(t3 == 0, '不存在的 IP 返回 0（未退化成全量）', 'total=%s' % t3)

    section('7. 研判队列（insight 新功能）')
    r = api_direct('insight-service', 8008, '/api/v1/insight/triage/queue?page=1&size=5')
    if r is None:
        # 端点名不确定时不误判为缺陷，明确记为"需人工确认"
        print('  [!] 研判队列端点未按预期响应，需人工确认路径')
        check(False, '研判队列接口可达', '无响应')
    else:
        check(r.get('code') == 200, '研判队列接口返回 200', str(r)[:120])

    section('8. 前端产物已更新')
    out, _, _ = sh("cat /var/www/html/index.html | grep -oE 'index-[A-Za-z0-9_-]+\\.js' | head -1")
    check(bool(out), '前端 index.html 引用了构建后的 js', out)
    out2, _, _ = sh("ls /var/www/html/static/*.js 2>/dev/null | wc -l")
    check(int(out2 or 0) > 0, '前端 static 目录有 js 产物', '%s 个' % out2)
    out3, _, _ = sh("grep -l 'groups/members' /var/www/html/static/*.js 2>/dev/null | wc -l")
    check(int(out3 or 0) > 0, '前端产物含 groups/members 调用（新代码已发布）', '%s 个文件' % out3)

    section('9. 日志无新增 ERROR 洪泛')

    def count_errors_since_start(container):
        """统计「本次容器启动之后」的 ERROR 数。

        不能用 `--since 5m`：刚部署/刚修配置时，日志里会留着修复前的错误，
        按时间窗统计会把"已经修好的旧错误"算成"正在发生的故障"，
        于是要么误报失败，要么逼着人把阈值调松。
        以容器 StartedAt 为界，才算真正"这次启动后有没有出问题"。
        """
        out, _, _ = sh("docker inspect %s --format '{{.State.StartedAt}}'" % container)
        started = out.strip()
        if not started:
            return -1
        # docker logs --since 接受 RFC3339，直接传 StartedAt
        out, _, _ = sh("docker logs --since %s %s 2>&1 | grep -c ERROR | head -1"
                       % (started, container))
        digits = re.findall(r'\d+', out or '')
        return int(digits[0]) if digits else 0

    n_err = count_errors_since_start('threat-service')
    check(0 <= n_err <= 3, 'threat 本次启动后 ERROR 数可控', '%d 条' % n_err)
    n_gw = count_errors_since_start('api-gateway')
    check(0 <= n_gw <= 3, '网关本次启动后 ERROR 数可控', '%d 条' % n_gw)

    print()
    print('=' * 72)
    print('通过 %d 项，失败 %d 项' % (PASS, FAIL))
    for f in FAILURES:
        print('  - ' + f)
    print('=' * 72)
    c.close()
    return 0 if FAIL == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
