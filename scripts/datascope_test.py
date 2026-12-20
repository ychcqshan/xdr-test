"""
验证 DataScope 的可见范围判定与 SQL 片段生成。

不启动 Spring / MySQL：把 Java 逻辑逐条对齐成等价实现，用于确认
"一级看全部、二级看本级及下级、三级看本级及部门"的边界是否正确，
以及生成的 SQL 条件与参数是否一一对应（错位会导致串号越权）。

这段逻辑与 DataScope.java 一一对应，任何一侧修改都必须同步另一侧。
"""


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


def sql_condition(kind, level):
    if kind == 'unrestricted':
        return None
    parts = []
    if level >= 1:
        parts.append('unit_level1 = ?')
    if level >= 2:
        parts.append('AND unit_level2 = ?')
    # 三四级放宽为"等于本级或尚未登记该级"：asset 表没有这两列，
    # 只存在于 asset_user，未登记使用人的终端天然为 NULL，严格等于会把它们全部滤掉
    if level >= 3:
        parts.append("AND (unit_level3 = ? OR unit_level3 IS NULL OR unit_level3 = '' OR unit_level3 = '-')")
    if level >= 4:
        parts.append("AND (unit_level4 = ? OR unit_level4 IS NULL OR unit_level4 = '' OR unit_level4 = '-')")
    return ' '.join(parts)


def sql_condition_named(kind, level):
    """命名占位符版本。语义必须与 sql_condition 一致。

    v2.16.1 起生产代码已不再用它配合 ${} 文本拼接（AlertMapper 改为 level + <if> 分支，
    彻底消除注入面）。这里保留一致性校验，是因为它同时充当"裁剪口径的可读规格"：
    两条路径若语义漂移，会出现"页面条数与顶部统计对不上"，而那种 bug 极难定位。
    """
    if kind == 'unrestricted':
        return None
    parts = []
    if level >= 1:
        parts.append('unit_level1 = #{u1}')
    if level >= 2:
        parts.append('AND unit_level2 = #{u2}')
    if level >= 3:
        parts.append("AND (unit_level3 = #{u3} OR unit_level3 IS NULL OR unit_level3 = '' OR unit_level3 = '-')")
    if level >= 4:
        parts.append("AND (unit_level4 = #{u4} OR unit_level4 IS NULL OR unit_level4 = '' OR unit_level4 = '-')")
    return ' '.join(parts) or None


def sql_args(kind, level, vals):
    if kind == 'unrestricted':
        return []
    u1, u2, u3, u4 = vals
    return {
        1: [u1],
        2: [u1, u2],
        3: [u1, u2, u3],
        4: [u1, u2, u3, u4],
    }.get(level, [])


CASES = [
    # (说明, role, u1, u2, u3, u4, dept, 期望 kind, 期望 level)
    ('ADMIN 无视组织，看全部', 'ADMIN', None, None, None, None, None, 'unrestricted', 0),
    ('ADMIN 即使填了组织也看全部', 'ADMIN', '集团', '分公司', None, None, None, 'unrestricted', 0),
    ('无组织的历史账号兜底不裁剪（线上 admin 即此情形）', 'OPERATOR', None, None, None, None, None, 'unrestricted', 0),
    ('一级单位看全部', 'AUDITOR', '集团', None, None, None, None, 'restricted', 1),
    ('二级单位：本级及下级', 'OPERATOR', '集团', '华北分公司', None, None, None, 'restricted', 2),
    ('三级单位：本级及部门', 'OPERATOR', '集团', '华北分公司', '北京营业部', None, '运维部', 'restricted', 3),
    ('四级单位', 'OPERATOR', '集团', '华北分公司', '北京营业部', '一组', '运维部', 'restricted', 4),
]

fail = 0
for desc, role, u1, u2, u3, u4, dept, want_kind, want_level in CASES:
    kind, level, *rest = scope_of(role, u1, u2, u3, u4, dept)
    ok = (kind == want_kind and level == want_level)
    if not ok:
        fail += 1
    print('%-4s %-42s -> kind=%-12s level=%d  (期望 %s/%d)'
          % ('PASS' if ok else 'FAIL', desc, kind, level, want_kind, want_level))

print()
print('=' * 96)
print('SQL 片段与参数对齐检查（错位会导致按别的单位过滤，属越权）')
print('=' * 96)

# 只校验受限情形：无条件/无参数必须成对出现
for desc, role, u1, u2, u3, u4, dept, _k, _l in CASES:
    kind, level, *vals_tuple = scope_of(role, u1, u2, u3, u4, dept)
    vals = (vals_tuple + [None] * 4)[:4]
    cond = sql_condition(kind, level)
    args = sql_args(kind, level, vals)
    if kind == 'unrestricted':
        ok = cond is None and len(args) == 0
        detail = '不裁剪'
    else:
        placeholders = cond.count('?') if cond else 0
        ok = placeholders == len(args) == level
        detail = 'cond=%r args=%r' % (cond, args)
    if not ok:
        fail += 1
    print('%-4s %-42s %s' % ('PASS' if ok else 'FAIL', desc, detail))

print()
print('=' * 96)
print('两种占位符版本的一致性检查（? 供 apply()，#{uN} 供 ${} 文本拼接）')
print('=' * 96)

# 关键回归：两者只在占位符形式不同，裁剪的层级与列必须完全一致。
# 一旦有人只改其中一侧，就会出现"列表裁了、统计没裁"这类静默越权。
for desc, role, u1, u2, u3, u4, dept, _k, _l in CASES:
    kind, level, *rest = scope_of(role, u1, u2, u3, u4, dept)
    pos = sql_condition(kind, level)
    named = sql_condition_named(kind, level)
    if kind == 'unrestricted':
        ok = pos is None and named is None
        detail = '两者均为 None'
    else:
        # 去掉占位符形态差异后，列名序列必须一致
        import re
        cols_pos = re.findall(r'unit_level\d', pos or '')
        cols_nam = re.findall(r'unit_level\d', named or '')
        ok = cols_pos == cols_nam
        detail = '列序列 %s' % (cols_pos,)
        # 命名版本不得残留 ?，位置版本不得残留 #{}
        if '?' in (named or ''):
            ok = False
            detail += ' 但命名版残留 ?'
        if '#{' in (pos or ''):
            ok = False
            detail += ' 但位置版残留 #{}'
    if not ok:
        fail += 1
    print('%-4s %-42s %s' % ('PASS' if ok else 'FAIL', desc, detail))

print()
if fail:
    print('!! %d 项不通过' % fail)
    raise SystemExit(1)
print('全部通过：可见范围判定、SQL 参数对齐、两种占位符一致性均符合预期')
