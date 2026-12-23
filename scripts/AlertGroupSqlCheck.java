import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xdr.threat.dto.AlertQuery;
import com.xdr.threat.model.Alert;
import com.xdr.threat.service.AlertService;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 归并视图的 SQL 结构校验。
 *
 * <p>为什么必须用真实 MyBatis-Plus 而不是读代码判断：
 * {@code selectMaps} + {@code groupBy} + 别名排序这三者组合时，
 * MP 会对 orderBy 入参做列名处理（可能加反引号），是否产出合法 SQL
 * 完全取决于框架行为，靠阅读无法确定。写一个等价实现只能证明"我以为 MP 会这样拼"。
 */
public class AlertGroupSqlCheck {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        AlertService svc = newService();

        AlertQuery q = new AlertQuery();
        q.setLevel("HIGH");
        q.setKeyword("基线");

        String sql = sqlOf(svc, q);
        System.out.println("=== 生成的 SQL 片段 ===");
        System.out.println(sql);
        System.out.println("=== 断言 ===");

        check("含 GROUP BY", sql.toUpperCase().contains("GROUP BY"));
        check("按三个键分组",
                sql.contains("agent_id") && sql.contains("threat_type") && sql.contains("title"));
        check("含 COUNT(*) 别名 occurrences", sql.contains("occurrences"));
        check("含 activeDays 聚合", sql.contains("activeDays"));
        check("level 映射为数值再取最大（防字典序错判）",
                sql.contains("WHEN 'CRITICAL' THEN 4"));

        // 关键：别名排序是否被 MP 破坏成非法列名
        boolean orderOk = sql.contains("ORDER BY lastSeen") || sql.contains("ORDER BY `lastSeen`");
        check("ORDER BY 使用别名且未被破坏", orderOk);

        // 用户条件必须仍在：归并视图不能绕过筛选
        check("保留了用户条件 level", sql.contains("level ="));
        // 关键词跨 4 个字段（title/description/agentId/ipAddress），故有 3 个 OR。
        // 首版写成 >=4 是断言本身写错（把"4 个字段"当成了"4 个 OR"）。
        check("保留了关键词多字段 or 分组", countOr(sql) >= 3);

        System.out.println();
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.exit(1);
        }
    }

    /** 统计 OR 出现次数，用于确认关键词的多字段 or 分组仍在 */
    private static int countOr(String sql) {
        int n = 0;
        String up = sql.toUpperCase();
        int i = 0;
        while ((i = up.indexOf(" OR ", i)) >= 0) {
            n++;
            i += 4;
        }
        return n;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("PASS " + name);
        } else {
            fail++;
            System.out.println("FAIL " + name);
        }
    }

    private static String sqlOf(AlertService svc, AlertQuery q) throws Exception {
        // 必须调用**生产代码**的 buildGroupQuery。首版这里自己另写了一份 select，
        // 导致断言的聚合列根本不在被测 SQL 里，4 项"失败"全是校验器的错。
        // 教训：凡是结构校验器，都要调用被测方法本身，不能自己复现一遍。
        Method m = AlertService.class.getDeclaredMethod("buildGroupQuery", AlertQuery.class);
        m.setAccessible(true);
        QueryWrapper<Alert> w = (QueryWrapper<Alert>) m.invoke(svc, q);
        // 关键：getCustomSqlSegment() 只含 WHERE/GROUP BY/ORDER BY，
        // SELECT 列在 getSqlSelect() 里。只取前者会误判"聚合列全丢了"。
        // MP 最终生成的是 SELECT <sqlSelect> FROM ... <sqlSegment>，两者要拼起来才完整。
        String select = w.getSqlSelect();
        return "SELECT " + (select == null ? "" : select) + " " + w.getCustomSqlSegment();
    }

    private static AlertService newService() throws Exception {
        for (Constructor<?> c : AlertService.class.getDeclaredConstructors()) {
            if (c.getParameterCount() == 4) {
                c.setAccessible(true);
                AlertService svc = (AlertService) c.newInstance(null, null, null, null);
                // policyServiceUrl 等 @Value 字段在裸构造后为 null，本校验不触网所以不影响
                for (Field f : AlertService.class.getDeclaredFields()) {
                    if (f.getName().endsWith("Url")) {
                        f.setAccessible(true);
                        try {
                            f.set(svc, "http://localhost:0");
                        } catch (Exception ignored) {
                        }
                    }
                }
                return svc;
            }
        }
        throw new IllegalStateException("未找到 4 参构造器");
    }
}
