import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xdr.threat.dto.AlertQuery;
import com.xdr.threat.model.Alert;
import com.xdr.threat.service.AlertService;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/**
 * 验证「单位筛选同时覆盖 alert 自有列与资产库反查 agentId」这条新增分支。
 *
 * 为什么必须单独验：
 * 1. 这是"有条件筛不到"的修复点。若 in 分支没进去，SQL 看起来完全正常，
 *    只是存量告警永远筛不出来——这类缺陷不会报错、只会让人以为"这个单位没告警"。
 * 2. 若 in 分支写在没有 and(...) 的位置，OR 会旁路 level/status，变成越权式误查。
 */
public class AlertUnitSqlCheck {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        AlertService svc = (AlertService) newInstanceWithoutCtor();
        Method m = AlertService.class.getDeclaredMethod(
                "buildQuery", AlertQuery.class, List.class);
        m.setAccessible(true);

        // --- A. 传了单位终端集合：必须出现 agent_id IN (...) 且被包在括号组里 ---
        AlertQuery q1 = new AlertQuery();
        q1.setLevel("HIGH");
        q1.setUnit("华北");
        QueryWrapper<Alert> w1 = (QueryWrapper<Alert>) m.invoke(svc, q1,
                Arrays.asList("AGENT-A", "AGENT-B"));
        String sql1 = "SELECT " + nz(w1.getSqlSelect()) + " " + w1.getCustomSqlSegment();
        System.out.println("[A] " + sql1);

        check(sql1.contains("agent_id IN"), "A1 单位筛选拼出了 agent_id IN 分支");
        check(sql1.contains("unit_level1 LIKE"), "A2 仍保留了 unit_level1 LIKE");
        check(sql1.contains("unit_level4 LIKE"), "A3 仍保留了 unit_level4 LIKE");
        // 参数值不在 SQL 文本里（MP 用 #{ew.paramNameValuePairs.MPGENVALn} 占位），
        // 所以要数 IN (...) 括号内的占位符个数，而不是找 "AGENT-A" 字面量。
        check(inPlaceholderCount(sql1) == 2,
                "A4 IN 列表放了 2 个占位符（不是只取第一个）  [实际 " + inPlaceholderCount(sql1) + " 个]");
        check(sql1.contains("AND (unit_level1 LIKE"), "A5 单位条件被 and(...) 包住，未与 level 平级");

        // --- B. 未传单位集合：不应出现 agent_id IN，退化行为要可预期 ---
        AlertQuery q2 = new AlertQuery();
        q2.setUnit("华北");
        QueryWrapper<Alert> w2 = (QueryWrapper<Alert>) m.invoke(svc, q2,
                java.util.Collections.emptyList());
        String sql2 = "SELECT " + nz(w2.getSqlSelect()) + " " + w2.getCustomSqlSegment();
        System.out.println("[B] " + sql2);
        check(!sql2.contains("agent_id IN"), "B1 空集合时不拼 agent_id IN（避免 IN () 语法错）");
        check(sql2.contains("unit_level1 LIKE"), "B2 空集合时仍按 alert 自有列筛");

        // --- C. 无单位条件：不应出现任何单位相关子句 ---
        AlertQuery q3 = new AlertQuery();
        q3.setLevel("LOW");
        QueryWrapper<Alert> w3 = (QueryWrapper<Alert>) m.invoke(svc, q3,
                Arrays.asList("AGENT-X"));
        String sql3 = "SELECT " + nz(w3.getSqlSelect()) + " " + w3.getCustomSqlSegment();
        System.out.println("[C] " + sql3);
        check(!sql3.contains("unit_level"), "C1 没传单位时不含 unit_level 条件");
        check(!sql3.contains("AGENT-X"), "C2 没传单位时不误用 agentId 集合");

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.out.println("存在失败项");
            System.exit(1);
        }
        System.out.println("全部通过：单位筛选双口径、空集合退化、无条件三态均符合预期");
    }

    /**
     * AlertService 是 @RequiredArgsConstructor，构造器参数会随字段变动。
     * buildQuery 不碰任何注入字段，所以直接用 Unsafe 分配实例、完全绕开构造器 ——
     * 这样本次改动增删依赖字段时，校验器不会因为"构造器签名变了"而假失败。
     */
    private static Object newInstanceWithoutCtor() throws Exception {
        java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return unsafe.allocateInstance(AlertService.class);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static int countOf(String s, String sub) {
        int n = 0, i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }

    /** 数 "agent_id IN (" 之后到配对右括号之间的占位符个数 */
    private static int inPlaceholderCount(String sql) {
        int at = sql.indexOf("agent_id IN (");
        if (at < 0) return 0;
        int start = at + "agent_id IN (".length();
        int end = sql.indexOf(')', start);
        if (end < 0) return 0;
        return countOf(sql.substring(start, end), "#{");
    }

    private static void check(boolean ok, String name) {
        if (ok) {
            pass++;
            System.out.println("PASS " + name);
        } else {
            fail++;
            System.out.println("FAIL " + name);
        }
    }
}
