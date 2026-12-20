"""
验证 v2.16.1 新增的越权防护与注册凭证校验。

三个待验证的问题（全部来自上一轮对比中发现的真实缺陷）：

  1. **身份头透传**：服务间 RestTemplate 调用若不带 X-User-* 头，
     下游 DataScope.current() 会判成 unrestricted，导致跨服务拼装的数据越界。
     → 验证拦截器的"取到什么就传什么、取不到就不传"的语义，以及不复制 Authorization。

  2. **按 agentId/alertId 直取**：列表已裁剪，但详情类接口只要改了 id 就能读别单位数据。
     → 验证归属校验的判定与 DataScope 的 SQL 口径一致（含三/四级容忍 '-'）。

  3. **注册凭证**：注册接口匿名可达，不校验凭证等于任何人可写数据。
     → 验证三态（已配置/未配置但显式放行/未配置且不放行）与常量时间比较。

不启动 Spring：把判定逻辑对齐成等价实现。任何一侧修改都要同步这里。
"""

HEADERS = ['X-User-Id', 'X-User-Name', 'X-User-Role',
           'X-User-Unit1', 'X-User-Unit2', 'X-User-Unit3', 'X-User-Unit4', 'X-User-Dept']

results = []


def check(name, ok, detail=''):
    results.append((name, ok, detail))


# ---------------------------------------------------------------- 1. 头透传

def intercept(incoming: dict) -> dict:
    """等价于 DataScopeHeaderInterceptor：只复制已存在的身份头，不复制 Authorization"""
    out = {}
    for h in HEADERS:
        v = incoming.get(h)
        if v is not None and str(v).strip():
            out[h] = v
        else:
            out.pop(h, None)
    return out


def test_header_passthrough():
    # 完整的二级单位用户上下文
    ctx = {'X-User-Id': '1001', 'X-User-Name': 'zhangsan', 'X-User-Role': 'USER',
           'X-User-Unit1': '集团', 'X-User-Unit2': '华北', 'Authorization': 'Bearer abc'}
    got = intercept(ctx)
    check('身份头完整透传', got.get('X-User-Unit1') == '集团' and got.get('X-User-Unit2') == '华北')
    check('不透传 Authorization（下游无验签密钥，复制只会制造假象）',
          'Authorization' not in got)

    # 无用户上下文（定时任务 / 探针上报）→ 一个头都不带，保持下游 unrestricted 兜底
    got2 = intercept({})
    check('无上下文时不注入任何身份头（不能凭空造出 unrestricted 以外的语义）', got2 == {})

    # 空白值不应写成空字符串头：空串会让下游 hasText 判 intext=false，
    # 但头存在这件事本身在某些代理/网关上会覆盖默认行为，不如直接不带
    got3 = intercept({'X-User-Unit1': '   '})
    check('空白身份头被丢弃而非写成空串', 'X-User-Unit1' not in got3)

    # 三/四级为空的二级用户：只带前两级
    got4 = intercept({'X-User-Unit1': '集团', 'X-User-Unit2': '华北',
                      'X-User-Unit3': '', 'X-User-Unit4': None})
    check('三四级为空时只透传前两级',
          got4.get('X-User-Unit1') == '集团' and 'X-User-Unit3' not in got4)


# ---------------------------------------------------------------- 2. 归属校验

def scope_of(role, u1, u2, u3, u4, dept=''):
    if role and role.upper() == 'ADMIN':
        return ('unrestricted', 0, None, None, None, None)
    if not u1:
        return ('unrestricted', 0, None, None, None, None)
    if not u2:
        return ('restricted', 1, u1, None, None, None)
    if not u3:
        return ('restricted', 2, u1, u2, None, None)
    if not u4:
        return ('restricted', 3, u1, u2, u3, None)
    return ('restricted', 4, u1, u2, u3, u4)


def assert_visible(scope, row) -> bool:
    """等价于 DataScope.allows()（v2.16.1 起资产/告警/基线/合规共用这一处判定）"""
    kind, level, u1, u2, u3, u4 = scope
    if kind == 'unrestricted':
        return True
    if level >= 1 and u1 and row.get('unit_level1') != u1:
        return False
    if level >= 2 and u2 and row.get('unit_level2') != u2:
        return False
    if level >= 3 and u3:
        v = row.get('unit_level3')
        # 未登记 / '-' 占位符一律放行，与 sqlCondition 的容忍口径一致
        if v is not None and v != '' and v != '-' and v != u3:
            return False
    if level >= 4 and u4:
        v = row.get('unit_level4')
        if v is not None and v != '' and v != '-' and v != u4:
            return False
    return True


def test_detail_ownership():
    s2 = scope_of('USER', '集团', '华北', '', '')       # 二级单位
    s3 = scope_of('USER', '集团', '华北', '北京营业部', '')  # 三级单位
    s4 = scope_of('USER', '集团', '华北', '北京营业部', '一组')  # 四级单位
    admin = scope_of('ADMIN', '集团', '华北', '', '')

    hb = {'unit_level1': '集团', 'unit_level2': '华北', 'unit_level3': '北京营业部'}
    hd = {'unit_level1': '集团', 'unit_level2': '华东', 'unit_level3': '上海分公司'}
    null3 = {'unit_level1': '集团', 'unit_level2': '华北', 'unit_level3': None}
    dash3 = {'unit_level1': '集团', 'unit_level2': '华北', 'unit_level3': '-'}

    check('二级用户：可读本单位终端', assert_visible(s2, hb))
    check('二级用户：不可读其他二级单位终端（改 agentId 也拿不到）', not assert_visible(s2, hd))
    check('三级用户：可读本部门终端', assert_visible(s3, hb))
    check('三级用户：不可读其他二级单位终端', not assert_visible(s3, hd))
    check('三级用户：三级未登记(NULL)的终端仍可见', assert_visible(s3, null3))
    check("三级用户：三级为 '-' 占位符的终端仍可见", assert_visible(s3, dash3))
    check('ADMIN：不受限', assert_visible(admin, hd))
    check('无组织账号：兜底不受限（避免升级后全员空列表）',
          assert_visible(scope_of('USER', '', '', '', ''), hd))

    # 三/四级口径必须与 SQL 一致，否则"列表能看到但详情说没有"
    check('归属判定与 SQL 裁剪口径一致（NULL/- 均视为未登记）',
          assert_visible(s4, null3) and assert_visible(s4, dash3))

    # 四级校验是 v2.16.1 统一口径时新补的：原资产/告警两份实现都没有比到第四级，
    # 等于四级用户能看到同部门内其他小组的终端
    other4 = {'unit_level1': '集团', 'unit_level2': '华北',
              'unit_level3': '北京营业部', 'unit_level4': '二组'}
    check('四级用户：不可读同部门其他小组的终端', not assert_visible(s4, other4))
    check('三级用户：可见本部门下各小组终端（层级不到四级，不参与比较）', assert_visible(s3, other4))


# ------------------------------------------------- 2b. 归属未知时的放行语义

def owning_visible(scope, owner) -> bool:
    """等价于 AssetOwnershipGuard.visible(agentId, scope, owner)：归属未知时放行"""
    kind, level, u1, u2, u3, u4 = scope
    if kind == 'unrestricted':
        return True
    if owner is None or not owner.get('unit_level1'):
        # 归属未知（asset 不可用 / 探针刚注册未登记）→ 放行，理由见 AssetOwnershipGuard 类注释
        return True
    return assert_visible(scope, owner)


def test_owner_resolution():
    s2 = scope_of('USER', '集团', '华北', '', '')
    mine = {'unit_level1': '集团', 'unit_level2': '华北'}
    other = {'unit_level1': '集团', 'unit_level2': '华东'}

    check('基线/合规：归属在本单位则可见', owning_visible(s2, mine))
    check('基线/合规：归属在他单位则不可见', not owning_visible(s2, other))
    check('归属未知(NULL)：放行（asset 抖动不能把功能打成空白）', owning_visible(s2, None))
    check('归属只有 agentId 未登记一级单位：视为未知并放行', owning_visible(s2, {}))
    check('ADMIN：归属未知与否都可见', owning_visible(scope_of('ADMIN', '', '', '', ''), other))



# ---------------------------------------------------------------- 3. 注册凭证

import hmac


def authenticate(configured: str, allow_unauth: bool, provided) -> bool:
    """等价于 AgentEnrollAuthenticator.authenticate（用 hmac.compare_digest 模拟常量时间比较）"""
    if not configured:
        return allow_unauth
    if not provided or not str(provided).strip():
        return False
    return hmac.compare_digest(configured, str(provided).strip())


def test_enroll_secret():
    check('已配置密钥：正确密钥放行', authenticate('s' * 32, False, 's' * 32))
    check('已配置密钥：错误密钥拒绝', not authenticate('s' * 32, False, 'wrong-secret-value-here'))
    check('已配置密钥：缺失密钥拒绝', not authenticate('s' * 32, False, None))
    check('已配置密钥：空白密钥拒绝', not authenticate('s' * 32, False, '   '))

    # fail-closed：未配置且未显式放行时必须拒绝，而不是默认放行
    check('未配置密钥 + 未显式放行：拒绝（fail-closed）', not authenticate('', False, 'anything'))
    check('未配置密钥 + 显式放行：允许（仅自测环境）', authenticate('', True, None))

    # 前导/尾随空格应被容忍：部署时从文档复制的密钥常带换行
    check('密钥前后空白被容忍', authenticate('s' * 32, False, '  ' + 's' * 32 + '\n'))

    # 长度不足应仅告警不拒绝（避免把运维锁在门外），但要在日志里提示
    check('短密钥不阻止注册（只告警）', authenticate('short', False, 'short'))


def main():
    test_header_passthrough()
    test_detail_ownership()
    test_owner_resolution()
    test_enroll_secret()

    print('-' * 92)
    passed = 0
    for name, ok, detail in results:
        print(f"{'PASS' if ok else 'FAIL'} {name}" + (f"  {detail}" if detail else ''))
        passed += 1 if ok else 0
    print('-' * 92)
    total = len(results)
    if passed == total:
        print(f'全部通过：{total} 项')
        return 0
    print(f'失败 {total - passed} 项 / 共 {total} 项')
    return 1


if __name__ == '__main__':
    raise SystemExit(main())
