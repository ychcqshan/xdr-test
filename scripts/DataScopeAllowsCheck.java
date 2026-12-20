import com.xdr.common.datascope.DataScope;

/**
 * 直接对真实的 DataScope.allows() 做判定矩阵验证。
 *
 * 与 scripts/authz_hardening_test.py 里的等价实现互补：
 * 那边验证的是"口径应该是什么"，这里验证"Java 代码实际是什么"，
 * 两者必须一致，否则等价实现只是自说自话。
 */
public class DataScopeAllowsCheck {

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (ok) {
            pass++;
        } else {
            fail++;
        }
    }

    public static void main(String[] args) {
        // ---- 层级推导 ----
        DataScope admin = DataScope.of("ADMIN", "集团", "华北", "", "", null);
        check("ADMIN 不受限", admin.isUnrestricted() && admin.allows("任意", "任意", "任意", "任意"));

        DataScope l1 = DataScope.of("USER", "集团", null, null, null, null);
        check("仅一级单位 = level 1", l1.getLevel() == 1);

        DataScope l2 = DataScope.of("USER", "集团", "华北", null, null, null);
        check("二级单位 = level 2", l2.getLevel() == 2 && !l2.isUnrestricted());

        DataScope l3 = DataScope.of("USER", "集团", "华北", "北京营业部", null, null);
        check("三级单位 = level 3", l3.getLevel() == 3);

        DataScope l4 = DataScope.of("USER", "集团", "华北", "北京营业部", "一组", null);
        check("四级单位 = level 4", l4.getLevel() == 4);

        DataScope none = DataScope.of("USER", null, null, null, null, null);
        check("无组织账号兜底不受限", none.isUnrestricted());

        // ---- 二级用户 ----
        check("二级：本单位可见", l2.allows("集团", "华北", "北京营业部", "一组"));
        check("二级：他单位不可见", !l2.allows("集团", "华东", "上海分公司", null));
        check("二级：一级不同不可见", !l2.allows("分公司", "华北", null, null));

        // ---- 三级用户：三/四级容忍未登记 ----
        check("三级：本部门可见", l3.allows("集团", "华北", "北京营业部", null));
        check("三级：三级为 NULL 仍可见", l3.allows("集团", "华北", null, null));
        check("三级：三级为空串仍可见", l3.allows("集团", "华北", "", null));
        check("三级：三级为 '-' 仍可见", l3.allows("集团", "华北", "-", null));
        check("三级：同级其他部门不可见", !l3.allows("集团", "华北", "天津营业部", null));
        check("三级：他单位不可见", !l3.allows("集团", "华东", "上海分公司", null));

        // ---- 四级用户：第四级也要比 ----
        check("四级：本组可见", l4.allows("集团", "华北", "北京营业部", "一组"));
        check("四级：同部门其他组不可见（v2.16.1 新补的第四级校验）",
                !l4.allows("集团", "华北", "北京营业部", "二组"));
        check("四级：四级未登记仍可见", l4.allows("集团", "华北", "北京营业部", null));

        // 三级用户不参与第四级比较：同部门各小组都算自己人
        check("三级：可见本部门下其他小组", l3.allows("集团", "华北", "北京营业部", "二组"));

        // ---- 与 SQL 口径一致性由既有 datascope_test.py / datascope_sql_test.py 覆盖 ----

        System.out.println("-".repeat(60));
        System.out.println(fail == 0 ? ("全部通过：" + pass + " 项") : ("失败 " + fail + " 项 / 共 " + (pass + fail) + " 项"));
        if (fail != 0) {
            System.exit(1);
        }
    }
}
