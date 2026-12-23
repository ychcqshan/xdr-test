"""
为本地测试库准备"带 IP 与单位"的告警样本。

为什么需要这一步
----------------
线上告警的 ip_address / unit_level* 是由 threat-service 在落库时回查
asset-service 的归属信息回填的。本地这套库里这四列**全部为空**（271 条 0 条有值），
于是"按 IP 筛选""按单位筛选"这两条新加的查询条件在本地根本走不到 ——
条件写得再对，没有数据也验证不出任何东西，等于绕过。

这里直接写受控样本，专为验证筛选语义设计：
  - 同一网段 192.168.86.x / 10.0.0.x / 172.16.5.x 三组，用来验证"网段 LIKE"
  - 单位覆盖完整四级、缺四级、四级为 '-' 占位符、以及未登记四种形态
  - 时间跨越 30 天，用来验证时间范围边界

不直接改已有 271 条真实告警：那是历史数据，改了会让"按等级统计"之类的
既有断言失真。新增独立样本、用完可删（--cleanup）。

用法
----
    python scripts/alert_query_fixture.py --db-port 3307
    python scripts/alert_query_fixture.py --db-port 3307 --cleanup
"""

import argparse
import subprocess
import sys

CONTAINER = 'xdr-mysql'

# (id 后缀, agent, level, status, threat_type, title, description, ip, u1, u2, u3, u4, person, 天数偏移)
ROWS = [
    # ---- 网段 A：192.168.86.x，完整四级单位 ----
    ('f001', 'AGENT-FIXTURE0001', 'CRITICAL', 'NEW', 'FILELESS',
     '可疑 PowerShell 脚本块: FIXTURE-A', '关键词样本 alpha 下载后执行',
     '192.168.86.11', '某集团公司', '华北分公司', '北京营业部', '一组', '张三', 1),
    ('f002', 'AGENT-FIXTURE0001', 'HIGH', 'ACKNOWLEDGED', 'SUSPICIOUS_COMMAND',
     '可疑命令执行: FIXTURE-B', '关键词样本 beta',
     '192.168.86.12', '某集团公司', '华北分公司', '北京营业部', '一组', '张三', 2),
    ('f003', 'AGENT-FIXTURE0002', 'MEDIUM', 'RESOLVED', 'BASELINE_VIOLATION',
     '基线偏差告警: PROCESS', '关键词样本 gamma',
     '192.168.86.13', '某集团公司', '华北分公司', '北京营业部', '-', '李四', 3),

    # ---- 网段 B：10.0.0.x，缺四级（空串） ----
    ('f004', 'AGENT-FIXTURE0003', 'HIGH', 'NEW', 'INTRUSION_TRACE',
     '终端入侵痕迹预警: FIXTURE-C', '关键词样本 delta',
     '10.0.0.21', '某集团公司', '华东分公司', '上海营业部', '', '王五', 5),
    ('f005', 'AGENT-FIXTURE0003', 'LOW', 'IGNORED', 'USB_POLICY_FAILED',
     '终端检测告警: FIXTURE-D', '关键词样本 epsilon',
     '10.0.0.22', '某集团公司', '华东分公司', '上海营业部', '', '王五', 6),

    # ---- 网段 C：172.16.5.x，只登记到二级 ----
    ('f006', 'AGENT-FIXTURE0004', 'CRITICAL', 'NEW', 'RANSOMWARE',
     '诱饵文件被动: FIXTURE-E', '关键词样本 zeta',
     '172.16.5.31', '某集团公司', '华南分公司', '', '', '', 10),
    ('f007', 'AGENT-FIXTURE0004', 'MEDIUM', 'NEW', 'SIGNATURE_MATCH',
     '命中攻击特征: FIXTURE-F', '关键词样本 eta',
     '172.16.5.32', '某集团公司', '华南分公司', '', '', '', 15),

    # ---- 完全未登记归属（模拟终端刚上线、使用人还没录） ----
    ('f008', 'AGENT-FIXTURE0005', 'LOW', 'NEW', 'USB_POLICY_FAILED',
     '终端检测告警: FIXTURE-G', '关键词样本 theta',
     '172.16.5.33', '', '', '', '', '', 20),

    # ---- 时间边界样本：最早与最晚各一条 ----
    ('f009', 'AGENT-FIXTURE0006', 'HIGH', 'NEW', 'FILELESS',
     '可疑 PowerShell 脚本块: FIXTURE-H', '关键词样本 iota',
     '192.168.86.44', '某集团公司', '西北分公司', '西安营业部', '二组', '赵六', 0),
    ('f010', 'AGENT-FIXTURE0007', 'CRITICAL', 'NEW', 'FILELESS',
     '可疑 PowerShell 脚本块: FIXTURE-I', '关键词样本 kappa',
     '192.168.86.45', '某集团公司', '西北分公司', '西安营业部', '二组', '赵六', 29),
]

MARKER = 'FIXTURE-'


def run_sql(sql, port):
    """在容器 MySQL 上执行 SQL。必须 --default-character-set=utf8mb4，否则中文变 ????。"""
    cmd = [
        'docker', 'exec', CONTAINER,
        'mysql', '-uroot', '-ppassword',
        '--default-character-set=utf8mb4', '-e', sql,
    ]
    env = {'MSYS_NO_PATHCONV': '1', 'PATH': ''}
    import os
    e = dict(os.environ)
    e['MSYS_NO_PATHCONV'] = '1'
    r = subprocess.run(cmd, capture_output=True, text=True, env=e, encoding='utf-8',
                       errors='replace')
    return r.returncode, (r.stdout or ''), (r.stderr or '')


def sql_quote(v):
    if v is None:
        return 'NULL'
    return "'" + str(v).replace('\\', '\\\\').replace("'", "''") + "'"


def build_insert():
    vals = []
    for (suffix, agent, level, status, ttype, title, desc, ip, u1, u2, u3, u4,
         person, days) in ROWS:
        rid = f'ffffffff-0000-4000-8000-0000000{suffix}'
        created = f'DATE_SUB(NOW(), INTERVAL {days} DAY)'
        vals.append('(' + ', '.join([
            sql_quote(rid), sql_quote(agent), sql_quote(level), sql_quote(status),
            sql_quote(ttype), sql_quote(title), sql_quote(desc),
            sql_quote(ip), sql_quote(u1), sql_quote(u2), sql_quote(u3), sql_quote(u4),
            sql_quote(person), '0', created, created,
        ]) + ')')
    return (
        'INSERT INTO xdr_threat.alert '
        '(id, agent_id, level, status, threat_type, title, description, '
        ' ip_address, unit_level1, unit_level2, unit_level3, unit_level4, '
        ' responsible_person, deleted, created_at, updated_at) VALUES '
        + ',\n'.join(vals)
        + ' ON DUPLICATE KEY UPDATE '
          'level=VALUES(level), status=VALUES(status), threat_type=VALUES(threat_type), '
          'title=VALUES(title), description=VALUES(description), '
          'ip_address=VALUES(ip_address), unit_level1=VALUES(unit_level1), '
          'unit_level2=VALUES(unit_level2), unit_level3=VALUES(unit_level3), '
          'unit_level4=VALUES(unit_level4), '
          'responsible_person=VALUES(responsible_person), deleted=0, '
          'created_at=VALUES(created_at), updated_at=VALUES(updated_at);'
    )


def cleanup():
    """
    删除样本用**物理删除**（DELETE），不是逻辑删除（UPDATE deleted=1）。

    理由：alert 表的 DELETE 走 MyBatis-Plus 逻辑删除，但这里是原生 SQL，
    直接 DELETE 才是物理删。留 deleted=1 的历史行会让后续"全量条数"断言
    把样本算进去却又查不出来，制造难以解释的偏差。
    """
    return ("DELETE FROM xdr_threat.alert WHERE agent_id LIKE 'AGENT-FIXTURE%';")


def count_marker():
    return ("SELECT COUNT(*) AS fixture_rows FROM xdr_threat.alert "
            "WHERE agent_id LIKE 'AGENT-FIXTURE%';")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--db-port', type=int, default=3307)
    ap.add_argument('--cleanup', action='store_true')
    args = ap.parse_args()

    if args.cleanup:
        code, out, err = run_sql(cleanup() + count_marker(), args.db_port)
        print(out or err)
        return 0 if code == 0 else 1

    code, out, err = run_sql(build_insert(), args.db_port)
    if code != 0:
        print('写入失败：')
        print(err)
        return 1
    code, out, err = run_sql(count_marker(), args.db_port)
    print(out.strip())
    print(f'已写入 {len(ROWS)} 条受控样本（agent_id 前缀 AGENT-FIXTURE）')
    return 0


if __name__ == '__main__':
    sys.exit(main())
