"""
用真实 SQL 引擎验证 DataScope 生成的过滤条件是否正确。

为什么需要这个脚本：
    datascope_test.py 只做字符串与参数个数的对齐检查，它能证明"问号个数对得上"，
    但证明不了"条件语义正确"。而单位裁剪出错的后果是双向的：
      - 过松 = 越权，看到别的单位数据；
      - 过严 = 空列表，数据在但用不了。
    这两种错在字符串层面都看不出来，必须在真实引擎上跑一遍看命中哪些行。

引擎选择：
    用标准库 sqlite3（内存库），不依赖 MySQL、不依赖 Docker。
    条件是纯 SQL，`=` / IS NULL / OR / AND 在 sqlite 与 MySQL 上语义一致，
    唯一差异是 MySQL 把 '' 与 NULL 分开处理，本脚本的数据同时覆盖两者，
    而这正是最容易出错的地方。

数据构造刻意制造边界：
    1 集团/华北/北京/一组      —— 完整四级
    2 集团/华北/北京/         —— 缺四级
    3 集团/华北/北京 但四级未登记(NULL) —— 只登记到三级
    4 集团/华北 (三级为空串)  —— 只登记到二级
    5 集团/华东/上海          —— 另一个二级分公司的三级单位
    6 集团/华北/天津          —— 同二级单位的兄弟三级单位
    7 (一级为空串)            —— 完全未登记归属的老资产
    8 (一级为 NULL)           —— 同上，另一种存储形态

这 8 条能同时暴露"漏看自己人"与"多看别人家"两类错误。
"""

import sqlite3

# 与 DataScope.of / sqlCondition 一一对应 -------------------------------------


def scope_of(role, u1, u2, u3, u4, dept):
    if role and role.upper() == 'ADMIN':
        return ('unrestricted', 0, None, None, None, None, None)
    if not u1:
        return ('unrestricted', 0, None, None, None, None, None)
    if not u2:
        return ('restricted', 1, u1, None, None, None, None)
    if not u3:
        return ('restricted', 2, u1, u2, None, None, None)
    if not u4:
        return ('restricted', 3, u1, u2, u3, None, dept)
    return ('restricted', 4, u1, u2, u3, u4, dept)


def sql_condition(level):
    parts = []
    if level >= 1:
        parts.append('unit_level1 = ?')
    if level >= 2:
        parts.append('AND unit_level2 = ?')
    if level >= 3:
        parts.append("AND (unit_level3 = ? OR unit_level3 IS NULL OR unit_level3 = '' OR unit_level3 = '-')")
    if level >= 4:
        parts.append("AND (unit_level4 = ? OR unit_level4 IS NULL OR unit_level4 = '' OR unit_level4 = '-')")
    return ' '.join(parts)


def sql_args(level, u1, u2, u3, u4):
    return {1: [u1], 2: [u1, u2], 3: [u1, u2, u3], 4: [u1, u2, u3, u4]}.get(level, [])


# 测试数据：id -> (u1, u2, u3, u4)
ROWS = {
    1: ('集团', '华北分公司', '北京营业部', '一组'),      # 完整四级
    2: ('集团', '华北分公司', '北京营业部', ''),          # 缺四级（空串）
    3: ('集团', '华北分公司', '北京营业部', None),        # 缺四级（NULL）
    4: ('集团', '华北分公司', '', ''),                    # 只到二级
    5: ('集团', '华东分公司', '上海营业部', '一组'),      # 另一个二级单位
    6: ('集团', '华北分公司', '天津营业部', ''),          # 同二级的兄弟三级
    7: ('', '', '', ''),                                  # 完全未登记（空串）
    8: (None, None, None, None),                          # 完全未登记（NULL）
    # 线上真实脏数据：前端表单把空层级序列化成 '-' 字面量。
    # 6 条 asset_user 里 5 条 unit_level4='-'，若不兼容，四级用户会看不到这些终端。
    9: ('集团', '华北分公司', '北京营业部', '-'),
    10: ('集团', '华北分公司', '-', '-'),
}

# (说明, role, u1, u2, u3, u4, dept, 期望能看到的 id 集合)
#
# 关于三级/四级期望里为什么包含 4：
#   第 4 行是「只登记到二级、三级为空」的终端。三级用户看到它，等于"本二级单位内
#   下级归属未登记的终端也可见"。这是刻意的取舍，不是漏配：
#     - 该终端仍在同一二级单位内，不构成跨单位越权；
#     - 若严格 `unit_level3 = ?`，这些终端会从三级用户视野里彻底消失，
#       而它们恰恰是最需要有人管的（归属没登记完）。
#   代价是多看到本二级单位内几条记录，换来"没有终端落在视野盲区"。
#   真正需要防的是跨二级单位泄漏，由下面的越权检查单独断言。
CASES = [
    ('ADMIN 看全部', 'ADMIN', None, None, None, None, None,
     {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}),
    ('无组织历史账号兜底看全部', 'OPERATOR', None, None, None, None, None,
     {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}),
    ('一级单位(集团) 看全部', 'AUDITOR', '集团', None, None, None, None,
     {1, 2, 3, 4, 5, 6, 9, 10}),
    ('二级(华北) 看本分公司全部及其下级', 'OPERATOR', '集团', '华北分公司', None, None, None,
     {1, 2, 3, 4, 6, 9, 10}),
    ('三级(北京营业部) 看本部门 + 下级未登记的', 'OPERATOR',
     '集团', '华北分公司', '北京营业部', None, '运维部', {1, 2, 3, 4, 9, 10}),
    ('四级(一组) 看本组 + 下级未登记的', 'OPERATOR',
     '集团', '华北分公司', '北京营业部', '一组', '运维部', {1, 2, 3, 4, 9, 10}),
]


def main():
    conn = sqlite3.connect(':memory:')
    cur = conn.cursor()
    cur.execute("""
        CREATE TABLE alert (
            id INTEGER PRIMARY KEY,
            unit_level1 TEXT, unit_level2 TEXT,
            unit_level3 TEXT, unit_level4 TEXT
        )
    """)
    for rid, (u1, u2, u3, u4) in ROWS.items():
        cur.execute('INSERT INTO alert VALUES (?,?,?,?,?)', (rid, u1, u2, u3, u4))
    conn.commit()

    fail = 0
    for desc, role, u1, u2, u3, u4, dept, expect in CASES:
        kind, level, s1, s2, s3, s4, _d = scope_of(role, u1, u2, u3, u4, dept)
        if kind == 'unrestricted':
            sql, args = 'SELECT id FROM alert', []
        else:
            sql = 'SELECT id FROM alert WHERE ' + sql_condition(level)
            args = sql_args(level, s1, s2, s3, s4)

        got = {r[0] for r in cur.execute(sql, args).fetchall()}
        ok = got == expect
        if not ok:
            fail += 1
            miss = sorted(expect - got)
            extra = sorted(got - expect)
            detail = '漏看=%s 越权=%s' % (miss or '无', extra or '无')
        else:
            detail = '命中 %s' % sorted(got)
        print('%-4s %-40s %s' % ('PASS' if ok else 'FAIL', desc, detail))

    # 单独把"不能越权"再钉一遍：任何角色都不允许看到 5(华东) 或 7/8(未登记)
    # 越权检查：只对"二级及以下"的角色断言不能看到另一个二级分公司(5)。
    # 一级单位(集团)本来就该看到全部，包括华东，属正常而非越权。
    print()
    print('-' * 92)
    for desc, role, u1, u2, u3, u4, dept, expect in CASES:
        kind, level, s1, s2, s3, s4, _d = scope_of(role, u1, u2, u3, u4, dept)
        if kind == 'unrestricted' or level < 2:
            continue
        sql = 'SELECT id FROM alert WHERE ' + sql_condition(level)
        got = {r[0] for r in cur.execute(sql, sql_args(level, s1, s2, s3, s4)).fetchall()}
        leak = 5 in got
        if leak:
            fail += 1
        print('%-4s 越权检查 %-34s %s'
              % ('FAIL' if leak else 'PASS', desc,
                 '看到华东分公司数据' if leak else '未跨二级单位'))

    # 再钉一条：受限角色必须仍然看得到"归属未登记"的终端，否则等于制造盲区。
    # 这是把上面 CASE 里的取舍变成硬性断言，防止后续"优化"时被误删。
    # 同时覆盖 9 号——线上真实存在的 unit_level4='-' 脏数据。
    print()
    print('-' * 92)
    for desc, role, u1, u2, u3, u4, dept, expect in CASES:
        kind, level, s1, s2, s3, s4, _d = scope_of(role, u1, u2, u3, u4, dept)
        if kind == 'unrestricted':
            continue
        sql = 'SELECT id FROM alert WHERE ' + sql_condition(level)
        got = {r[0] for r in cur.execute(sql, sql_args(level, s1, s2, s3, s4)).fetchall()}
        # 三级/四级角色应当仍能看到：4 号（只登记到二级）、9 号（四级为 '-' 占位符）
        if level >= 3:
            missing = [i for i in (4, 9) if i not in got]
            if missing:
                fail += 1
            print('%-4s 盲区检查 %-34s %s'
                  % ('FAIL' if missing else 'PASS', desc,
                     '被过滤掉的行=%s' % missing if missing
                     else "未登记/占位符终端(V4,V9)仍可见"))

    conn.close()
    print()
    if fail:
        print('!! %d 项不通过' % fail)
        raise SystemExit(1)
    print('全部通过：真实 SQL 引擎下，6 种角色形态的可见集合与预期完全一致，且无跨单位泄漏')


if __name__ == '__main__':
    main()
