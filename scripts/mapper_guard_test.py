"""
静态守卫：拦截 MyBatis-Plus 与 MyBatis 的两类占位符误用。

为什么需要这个脚本
------------------
v2.16.1 上线验证时踩到一个单测完全覆盖不到的缺陷：

    AlertService 里写了 apply("unit_level1 = ?", args)

MyBatis-Plus 的 `QueryWrapper.apply(String, Object...)` 不认 JDBC 的 `?`，
它按 `{0}` / `{1}` 做文本替换。参数给了但 SQL 里没有 `{0}`，直接抛：

    MybatisPlusException: Please check the syntax correctness! sql not contains: "{0}"

后果的可怕之处在于**它是分角色的**：ADMIN 走 unrestricted() 不拼这段条件，
所以管理员页面一切正常；只有非管理员必然 500 —— 而现场用户绝大多数是非管理员。
"用 admin 点一遍"这种验收流程 100% 漏掉它。

同类隐患还有 `${}`：它是字符串直接插入 SQL，当前取值只来自固定的
DataScope.sqlConditionNamed() 所以现网安全，但这份安全依赖一个**看不见的契约**
（"调用方只传固定片段"），后来者换成拼参数就是注入，而审查时 `${x}` 看起来
和普通变量没区别。

这两个问题都是编译能过、单测能过、admin 手点能过，只在真实非管理员请求下爆炸。
因此固化为静态检查：改回旧写法时 CI 立刻红，而不是等线上用户报 500。

检查项
------
  A. QueryWrapper.apply(...) 的 SQL 字符串里不得出现 `?`（应改用 `{0}` 或逐级 eq）
  B. @Select/@Update/@Delete/@Insert 注解里不得出现 `${...}`（应改 `#{...}`）
  C. AlertMapper 三条裁剪统计必须按 level 逐级 <if> + #{uN} 绑定
  D. 告警列表与统计必须同源（同一套裁剪方法），防止"列表 13、统计 71"

不做的事
--------
不解析 Java 语法树。用正则做保守匹配，宁可误报让人看一眼，
也不要漏报——漏报的代价是线上 500。
"""

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SERVER = os.path.join(ROOT, 'xdr-server')

PASS = 0
FAIL = 0
FAILURES = []


def check(cond, label, detail=''):
    global PASS, FAIL
    if cond:
        PASS += 1
    else:
        FAIL += 1
        FAILURES.append(f'{label}' + (f' :: {detail}' if detail else ''))
        print(f'  FAIL  {label}' + (f'  ({detail})' if detail else ''))


def java_files(base):
    for dirpath, _, names in os.walk(base):
        for n in names:
            if n.endswith('.java'):
                yield os.path.join(dirpath, n)


def strip_comments(src):
    """
    去掉 // 与 /* */ 注释，避免把文档里作为反例写出的 `apply("... = ?")`
    当成本体代码误报。注释里出现错误写法恰恰是好事（说明有解释）。
    """
    out = []
    i = 0
    n = len(src)
    in_str = False
    in_char = False
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ''
        if in_str:
            out.append(c)
            if c == '\\':
                if nxt:
                    out.append(nxt)
                    i += 2
                    continue
            elif c == '"':
                in_str = False
            i += 1
            continue
        if in_char:
            out.append(c)
            if c == '\\':
                if nxt:
                    out.append(nxt)
                    i += 2
                    continue
            elif c == "'":
                in_char = False
            i += 1
            continue
        if c == '"':
            in_str = True
            out.append(c)
            i += 1
            continue
        if c == "'":
            in_char = True
            out.append(c)
            i += 1
            continue
        if c == '/' and nxt == '/':
            while i < n and src[i] != '\n':
                i += 1
            continue
        if c == '/' and nxt == '*':
            i += 2
            while i + 1 < n and not (src[i] == '*' and src[i + 1] == '/'):
                i += 1
            i += 2
            continue
        out.append(c)
        i += 1
    return ''.join(out)


def rel(path):
    """相对路径，跨盘符时回退为绝对路径（函数要被单测复用，不能假设同盘）。"""
    try:
        return os.path.relpath(path, ROOT)
    except ValueError:
        return path


# ---------------------------------------------------------------- A: apply(?)

# QueryWrapper.apply("... = ?", args) —— SQL 片段里带 ? 就是错的。
# 注意排除 insight 的 `tool.executor().apply(args, bound)`，那是函数式接口调用，
# 第一个参数不是字符串且 SQL 特征不匹配，靠“字符串里含 = ?”这一条件天然排除。
APPLY_RE = re.compile(r'\.apply\s*\(\s*"((?:[^"\\]|\\.)*)"')


def check_apply_placeholder():
    print('[A] QueryWrapper.apply 不得使用 JDBC 的 ? 占位符')
    offenders = []
    for path in java_files(SERVER):
        with open(path, encoding='utf-8', errors='replace') as f:
            raw = f.read()
        src = strip_comments(raw)
        for m in APPLY_RE.finditer(src):
            sql = m.group(1)
            # 只看真正像 SQL 条件的片段
            if '=' not in sql and 'like' not in sql.lower():
                continue
            if '?' in sql:
                line = src[:m.start()].count('\n') + 1
                offenders.append(f'{rel(path)}:{line} -> {sql}')
    check(not offenders,
          'apply(...) 中不存在 ? 占位符（应改 {0}/逐级 eq）',
          '; '.join(offenders[:5]))


# ---------------------------------------------------------------- B: ${} in mapper

MAPPER_ANNOT_RE = re.compile(
    r'@(Select|Update|Delete|Insert)\s*\(\s*((?:"(?:[^"\\]|\\.)*"\s*\+?\s*)+)\)',
    re.S)
DOLLAR_RE = re.compile(r'\$\{')


def check_dollar_in_mapper():
    print('[B] Mapper 注解 SQL 不得使用 ${} 文本替换')
    offenders = []
    for path in java_files(SERVER):
        with open(path, encoding='utf-8', errors='replace') as f:
            raw = f.read()
        src = strip_comments(raw)
        for m in MAPPER_ANNOT_RE.finditer(src):
            body = m.group(2)
            # 去掉注释性说明里的示例：这里 body 已来自去注释后的源码
            if DOLLAR_RE.search(body):
                line = src[:m.start()].count('\n') + 1
                snip = body[:120].replace('\n', ' ')
                offenders.append(f'{rel(path)}:{line} -> {snip}')
    check(not offenders,
          'Mapper 注解内不存在 ${}（值全部走 #{} 绑定）',
          '; '.join(offenders[:5]))


# ---------------------------------------------------------------- C: AlertMapper 结构

def alert_mapper_path():
    """
    运行时解析，不在模块加载时固化。
    负向自检会临时改写 SERVER 指向构造出来的坏代码；
    若这里是模块级常量，检查会一直读真实源码（永远是好的），
    守卫就变成"永远通过"的摆设——这类自欺的检查比没有更危险。
    """
    return os.path.join(
        SERVER, 'threat-service', 'src', 'main', 'java',
        'com', 'xdr', 'threat', 'mapper', 'AlertMapper.java')


# 只列「必须按 level 逐级裁剪」的统计方法。
#
# 原来的第三项是 'rankByUnit'，但 AlertMapper 里早已没有这个方法——现名
# rankByAgentUnit()，且它是按 agent_id/unit 分组的普通聚合，SQL 里根本没有
# level 条件，本来就不该要求 level 逐级 <if>。名字过期 + 语义不符，
# 导致守卫长期红着一条（实测 FAIL 1）。红灯挂久了就没人看，等于没守卫，
# 所以要么改对、要么移出——这里是移出。
SCOPED_METHODS = ['countByLevelScoped', 'countByDayScoped']


def _iter_annotations(src, anno):
    """
    遍历 `@anno(` 开头的注解，用括号平衡取出注解体，再取其后的方法签名。
    返回 [(注解体, 方法签名)]。

    不用"从方法名往回找分号"的写法：SQL 字符串里本身就有分号/引号，
    回溯会切到字符串中间（实测 `'-'`、`''` 这类片段会污染边界判断），
    括号平衡是唯一稳定的定位方式。
    """
    for m in re.finditer(r'@' + anno + r'\s*\(', src):
        i = m.end() - 1
        depth = 0
        n = len(src)
        body = None
        while i < n:
            c = src[i]
            if c == '"':
                i += 1
                while i < n:
                    if src[i] == '\\':
                        i += 2
                        continue
                    if src[i] == '"':
                        break
                    i += 1
            elif c == '(':
                depth += 1
            elif c == ')':
                depth -= 1
                if depth == 0:
                    body = src[m.end():i]
                    break
            i += 1
        if body is None:
            continue
        # 注解之后的签名：到下一个 '{' 或 ';' 之前
        j = i + 1
        end = n
        while j < n:
            if src[j] in '{;':
                end = j
                break
            j += 1
        yield body, src[i + 1:end]


def _method_annotation_sql(src, method_name):
    for body, sig in _iter_annotations(src, 'Select'):
        if re.search(r'\b' + re.escape(method_name) + r'\s*\(', sig):
            return body
    return None


def check_alert_mapper_structure():
    print('[C] AlertMapper 裁剪统计必须按 level 逐级 <if> + #{uN}')
    path = alert_mapper_path()
    if not os.path.exists(path):
        check(False, 'AlertMapper.java 存在', path)
        return
    with open(path, encoding='utf-8', errors='replace') as f:
        src = strip_comments(f.read())

    for name in SCOPED_METHODS:
        sql = _method_annotation_sql(src, name)
        if sql is None:
            check(False, f'{name} 有 @Select 注解')
            continue
        flat = re.sub(r'\s+', ' ', sql)
        check('<script>' in flat,
              f'{name} 使用 <script> 动态 SQL')
        check('${' not in flat,
              f'{name} 不含 ${{}} 文本替换')
        # 逐级条件：level >= 1..4 各自一个 <if>，且值走 #{uN}
        for lv in (1, 2, 3, 4):
            has_if = re.search(rf"level\s*&gt;=\s*{lv}", flat) or \
                     re.search(rf"level\s*>=\s*{lv}", flat)
            check(bool(has_if), f'{name} 含 level >= {lv} 的 <if>')
            check(f'#{{u{lv}}}' in flat, f'{name} 使用 #{{u{lv}}} 绑定')
        # 三/四级必须容忍 NULL、空串、'-'（线上 asset_user 空层级写成 '-' 字面量）
        for lv in (3, 4):
            col = f'unit_level{lv}'
            check(f'{col} IS NULL' in flat, f'{name} {col} 容忍 NULL')
            check(f"{col} = ''" in flat, f"{name} {col} 容忍空串")
            check(f"{col} = '-'" in flat, f"{name} {col} 容忍 '-'")
        # 参数声明必须齐全，否则运行时 BindingException
        for lv in (1, 2, 3, 4):
            check(re.search(rf'@Param\("u{lv}"\)', src) is not None,
                  f'{name} 声明 @Param("u{lv}")')


# ---------------------------------------------------------------- D: 列表与统计同源


def check_same_source():
    print('[D] 告警列表与统计必须走同一套裁剪口径')
    svc = os.path.join(SERVER, 'threat-service', 'src', 'main', 'java',
                       'com', 'xdr', 'threat', 'service', 'AlertService.java')
    if not os.path.exists(svc):
        check(False, 'AlertService.java 存在')
        return
    with open(svc, encoding='utf-8', errors='replace') as f:
        src = strip_comments(f.read())

    # 统计路径：getStats 必须调用按 level 裁剪的 mapper，而不是 count(null)
    stats = src.find('getStats')
    check(stats > 0, 'AlertService.getStats 存在')
    # 反例：selectCount(null) 会统计全库，绕过裁剪
    check('selectCount(null)' not in src,
          '不存在 selectCount(null)（会统计全库、绕过裁剪）')
    # 正例：统计必须引到 DataScope 的 level，交给 mapper 的 <if> 分支
    check('countByLevelScoped' in src,
          'getStats 使用 countByLevelScoped（按 level 裁剪）')
    check('countByDayScoped' in src,
          '趋势使用 countByDayScoped（按 level 裁剪）')
    # 列表侧必须套 applyDataScope 或 scopeWrapper，二者都必须用逐级 eq
    has_scope_apply = ('applyDataScope(' in src) or ('scopeWrapper(' in src)
    check(has_scope_apply, '列表侧存在 applyDataScope/scopeWrapper')
    # 若仍存在 apply(..., ? 的形式，A 项已拦；这里再确认没有把 ? 塞进 eq 的变体
    check(re.search(r'\.eq\s*\(\s*"[^"]*"\s*,\s*"[^"]*\?\s*"', src) is None,
          '不存在把 ? 当值传给 eq 的写法')


def check_export_and_group_scoped():
    """
    导出与归并视图必须受组织裁剪约束。

    为什么单独立一条守卫：导出不分页、直接吐全量，是**最容易被写成越权旁路**的接口
    （列表看不到、导出全都有）。归并视图同理——它换了聚合维度，
    很容易在重写查询时把 applyDataScope 漏掉，而漏掉的表现是"导出/归并比列表多出别人的数据"，
    不会报任何错，只有比对两个结果的条数才能发现。

    当前实现的做法是复用 buildQuery + applyDataScope：
    归并走 buildGroupQuery，导出走 exportCsv，两者都必须在方法体内出现 applyDataScope。
    """
    print('[E] 导出/归并必须复用同一套组织裁剪')
    svc = os.path.join(SERVER, 'threat-service', 'src', 'main', 'java',
                       'com', 'xdr', 'threat', 'service', 'AlertService.java')
    if not os.path.exists(svc):
        check(False, 'AlertService.java 存在')
        return
    with open(svc, encoding='utf-8', errors='replace') as f:
        src = strip_comments(f.read())

    def body_of(name):
        """
        截取方法体：从方法定义行起，到**下一个同级方法定义行**止。

        踩过两次坑，记录在此避免再犯：
        1. 首版用 find(name) 会命中调用处（listAlertGroups 里的 buildGroupQuery(q)），
           截出的"方法体"不含实现，误报"没有 applyDataScope"。
        2. 用正则匹配返回类型时，`QueryWrapper<Alert>` 含泛型和空格，简单 \\w+ 匹配不到，
           导致整段截取返回空串、所有断言一起失败。
        因此这里改为：先定位 `name(` 且该行不是调用语句（行内不含 '=' 或 '.' 前缀），
        再向后找到下一个以 4 空格缩进开始、且以 '{' 结尾的方法签名。
        """
        lines = src.split('\n')
        start = -1
        for idx, line in enumerate(lines):
            # 方法定义：以 4 空格缩进开头（排除调用语句的更深缩进），且含 name(
            if (re.match(r'^    \S', line)
                    and re.search(r'\b' + re.escape(name) + r'\s*\(', line)
                    and not line.strip().startswith('//')):
                start = idx
                break
        if start < 0:
            return ''
        # 签名可能跨多行（参数多时换行），向后找到 '{' 才是方法体起点
        body_start = start
        for idx in range(start, min(start + 6, len(lines))):
            if lines[idx].rstrip().endswith('{'):
                body_start = idx
                break
        out = []
        for line in lines[body_start:]:
            out.append(line)
            # 下一个方法定义：4 空格缩进 + 以 { 结尾 + 不是首行
            if len(out) > 1 and re.match(r'^    \S', line) and line.rstrip().endswith('{'):
                out.pop()
                break
        return '\n'.join(out)

    export_body = body_of('exportCsv')
    check(bool(export_body), 'exportCsv 方法存在')
    check('applyDataScope' in export_body, 'exportCsv 内部调用 applyDataScope（不得越权导出）')
    check('buildQuery' in export_body, 'exportCsv 复用 buildQuery（条件与列表同源）')

    group_body = body_of('buildGroupQuery')
    check(bool(group_body), 'buildGroupQuery 方法存在')
    check('applyDataScope' in group_body, 'buildGroupQuery 内部调用 applyDataScope')
    check('buildQuery' in group_body, 'buildGroupQuery 复用 buildQuery')

    # 批量改状态也必须逐条校验可见性，不能一条 UPDATE 了事
    batch_body = body_of('batchUpdateStatus')
    check(bool(batch_body), 'batchUpdateStatus 方法存在')
    check('allows(' in batch_body, 'batchUpdateStatus 逐条校验可见性（allows）')


def main():
    print(f'扫描目录：{os.path.relpath(SERVER, ROOT)}')
    print('-' * 66)
    check_apply_placeholder()
    check_dollar_in_mapper()
    check_alert_mapper_structure()
    check_same_source()
    check_export_and_group_scoped()
    print('-' * 66)
    print(f'通过 {PASS} 项，失败 {FAIL} 项')
    if FAIL:
        print('\n失败明细：')
        for f in FAILURES:
            print(f'  - {f}')
        return 1
    print('全部通过：apply 占位符、${} 拼接、AlertMapper 裁剪结构、列表统计同源、导出归并裁剪')
    return 0


if __name__ == '__main__':
    sys.exit(main())
