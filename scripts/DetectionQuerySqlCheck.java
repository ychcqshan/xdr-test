import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xdr.common.datascope.DataScope;
import com.xdr.common.datascope.DataScopeHeaders;
import com.xdr.threat.dto.DetectionQuery;
import com.xdr.threat.model.Detection;
import com.xdr.threat.service.DetectionService;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * 用**真实 MyBatis-Plus** 验证检测发现筛选条件生成的 SQL 是否正确。
 *
 * <h3>为什么必须调真代码而不是写等价实现</h3>
 * 本类要验证的核心风险是「括号分组」：{@code query.and(w -> w.like(..).or().like(..))}
 * 到底会不会加括号。如果不会，生成的 SQL 是
 * {@code ... AND severity = ? AND rule_name LIKE ? OR summary LIKE ? OR ...}，
 * 而 SQL 的 AND 优先级高于 OR，实际语义变成
 * {@code (severity=? AND rule_name LIKE ?) OR summary LIKE ? OR ...} ——
 * <b>等级、状态、以及数据权限的单位条件全部被旁路</b>，且不报任何错。
 * 等价实现只能证明"我以为 MyBatis-Plus 会加括号"。
 *
 * <h3>数据权限的裁剪必须单独验</h3>
 * {@code applyDataScope} 是 private，且依赖 {@code DataScope.current()} 从
 * ThreadLocal 取身份头。所以这里设好 DataScope 后再调 buildQuery + applyDataScope，
 * 断言生成的 SQL 里真的出现了 unit_level1 = ?。
 * 只验 buildQuery 是不够的：它不含裁剪，全绿也不代表越权被挡住了。
 *
 * 编译运行（classpath 用 Windows 分号分隔；Git Bash 的 /tmp 与 java -cp 不通）：
 *   mvn -q -o -pl common,threat-service compile
 *   mvn -q -o -pl threat-service dependency:build-classpath -Dmdep.outputFile=cp.txt
 *   javac -encoding UTF-8 -cp "threat-service/target/classes;$(cat threat-service/cp.txt)" \
 *         -d artifacts/dcheck scripts/DetectionQuerySqlCheck.java
 *   java -cp "threat-service/target/classes;$(cat threat-service/cp.txt);artifacts/dcheck" DetectionQuerySqlCheck
 */
public class DetectionQuerySqlCheck {

    private static int pass = 0;
    private static int fail = 0;

    private static void check(boolean ok, String label, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + label
                + (detail == null || detail.isEmpty() ? "" : "  [" + detail + "]"));
        if (ok) {
            pass++;
        } else {
            fail++;
        }
    }

    /** 取真实的 DetectionService 实例（buildQuery / applyDataScope 都不依赖主要注入字段） */
    private static DetectionService newService() throws Exception {
        for (Constructor<?> c : DetectionService.class.getDeclaredConstructors()) {
            if (c.getParameterCount() == 4) {
                c.setAccessible(true);
                return (DetectionService) c.newInstance(null, null, null, null);
            }
        }
        throw new IllegalStateException(
                "未找到 4 参构造器——@RequiredArgsConstructor 的字段可能已变更，"
                        + "本检查需要同步更新（否则会静默跳过全部断言）");
    }

    private static String segment(QueryWrapper<Detection> w) {
        return w.getCustomSqlSegment()
                .replaceAll("#\\{[^}]*}", "?")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** 去掉所有括号内容，得到「扁平化」SQL：若 OR 与 AND 平铺，这里就能看出来 */
    private static String flatten(String sql) {
        return sql.replace("(", "").replace(")", " ").replaceAll("\\s+", " ").trim();
    }

    private static int[] parens(String sql) {
        int open = 0, close = 0;
        for (char c : sql.toCharArray()) {
            if (c == '(') {
                open++;
            } else if (c == ')') {
                close++;
            }
        }
        return new int[] { open, close };
    }

    @SuppressWarnings("unchecked")
    private static QueryWrapper<Detection> callBuild(DetectionService svc, DetectionQuery q) throws Exception {
        Method m = DetectionService.class.getDeclaredMethod("buildQuery", DetectionQuery.class, List.class);
        m.setAccessible(true);
        return (QueryWrapper<Detection>) m.invoke(svc, q, List.of());
    }

    /**
     * 调**最终**查询构造（业务条件 + 组织裁剪 + 排序），这是 list() 实际使用的那一条。
     *
     * <p>为什么不再单独调 buildQuery + applyDataScope：那样只验证了"两个方法各自写对了"，
     * 验证不了"list 真的调了剪裁"。实测教训——把 list 里的 applyDataScope 注释掉后，
     * 走两步拼接的校验脚本依然 25 项全绿，因为脚本自己把剪裁补上了。
     * 校验必须与生产走同一条路径，否则它是自证清白。
     */
    @SuppressWarnings("unchecked")
    private static QueryWrapper<Detection> callScoped(DetectionService svc, DetectionQuery q) throws Exception {
        Method m = DetectionService.class.getDeclaredMethod("buildScopedQuery", DetectionQuery.class);
        m.setAccessible(true);
        return (QueryWrapper<Detection>) m.invoke(svc, q);
    }

    public static void main(String[] args) throws Exception {
        DetectionService svc = newService();

        System.out.println("=".repeat(96));
        System.out.println("A. 关键词 / 单位模糊条件的括号分组（错了会旁路等级与状态）");
        System.out.println("=".repeat(96));

        DetectionQuery q1 = new DetectionQuery();
        q1.setKeyword("nginx");
        QueryWrapper<Detection> w1 = callBuild(svc, q1);
        String s1 = segment(w1);
        System.out.println("  仅关键词 -> " + s1);
        check(parens(s1)[0] > 0 && parens(s1)[0] == parens(s1)[1],
                "A1 关键词条件括号成对", "open=" + parens(s1)[0] + " close=" + parens(s1)[1]);
        check(s1.toUpperCase().contains("OR"), "A1 关键词组内是 OR 并集", s1);

        DetectionQuery q2 = new DetectionQuery();
        q2.setSeverity("critical");
        q2.setStatus("NEW");
        q2.setRuleId("CHAIN-WEB-SPAWN-SHELL");
        q2.setKeyword("nginx");
        String s2 = segment(callBuild(svc, q2));
        System.out.println("  等级+状态+规则+关键词 -> " + s2);
        check(s2.contains("severity = ?"), "A2 含等级条件", s2);
        check(s2.contains("status = ?"), "A2 含状态条件", s2);
        check(s2.contains("rule_id = ?"), "A2 含规则条件", s2);
        // 扁平化后 < 不应出现 "... severity = ? AND ... OR summary LIKE ?" 这种平铺。
        // 判据：level/status/rule 三个条件必须全部出现在第一个 OR 之前。
        String flat = flatten(s2);
        int firstOr = flat.toUpperCase().indexOf(" OR ");
        int lastEq = Math.max(flat.indexOf("rule_id = ?"), Math.max(flat.indexOf("severity = ?"), flat.indexOf("status = ?")));
        check(firstOr > lastEq,
                "A2 三个精确条件都在第一个 OR 之前（OR 未旁路）",
                "firstOr=" + firstOr + " lastEq=" + lastEq);

        DetectionQuery q3 = new DetectionQuery();
        q3.setUnit("信息中心");
        q3.setSeverity("HIGH");
        String s3 = segment(callBuild(svc, q3));
        System.out.println("  单位+等级 -> " + s3);
        check(s3.contains("unit_level1 LIKE ?") || s3.contains("unit_level1 LIKE"),
                "A3 单位条件覆盖 unit_level1", s3);
        // 单位条件里有四个 like + 可能的 in，全部要被一层 and 圈住
        String flat3 = flatten(s3);
        check(flat3.toUpperCase().indexOf(" OR ") > flat3.indexOf("severity = ?"),
                "A3 等级条件在单位 OR 组之前（未被旁路）", flat3);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("B. 数据权限裁剪必须真的落到 WHERE 上");
        System.out.println("=".repeat(96));

        // B1: 不受限（无身份头）→ 不应出现 unit_level 条件
        DataScopeTestHelper.setUnrestricted();
        check(DataScope.current().isUnrestricted(), "B0 无请求上下文时 DataScope 为不受限", "");
        DetectionQuery qb = new DetectionQuery();
        String sb = segment(callScoped(svc, qb));
        System.out.println("  无身份头（不受限） -> " + (sb.isEmpty() ? "(空 WHERE)" : sb));
        check(!sb.contains("unit_level1"), "B1 不受限时不裁剪", sb);

        // B2: 一级单位 → 必须出现 unit_level1 = ?
        DataScopeTestHelper.setScoped(1, "某省厅", null, null, null);
        check(DataScopeTestHelper.levelIs(1), "B0 一级单位被正确判级（否则下面的断言在验空气）",
                "level=" + DataScope.current().getLevel());
        check("某省厅".equals(DataScope.current().getUnit1()),
                "B0 中文单位名经过编码/解码后仍是原值（解码链路正确）",
                "unit1=" + DataScope.current().getUnit1());
        String sb2 = segment(callScoped(svc, new DetectionQuery()));
        System.out.println("  一级单位 -> " + sb2);
        check(sb2.contains("unit_level1 = ?"), "B2 一级裁剪落到 WHERE", sb2);
        check(!sb2.contains("unit_level2"), "B2 只有一级，不该出现二级条件", sb2);

        // B3: 四级 → 一~四都要有，且三/四级必须容忍未登记
        DataScopeTestHelper.setScoped(4, "某省厅", "某市局", "某支队", "某大队");
        check(DataScopeTestHelper.levelIs(4), "B0 四级单位被正确判级", "level=" + DataScope.current().getLevel());
        String sb3 = segment(callScoped(svc, new DetectionQuery()));
        System.out.println("  四级单位 -> " + sb3);
        for (int lv = 1; lv <= 4; lv++) {
            final int L = lv;
            check(sb3.contains("unit_level" + L + " = ?"), "B3 含 unit_level" + L, sb3);
        }
        check(sb3.contains("IS NULL"), "B3 三/四级容忍未登记（IS NULL）", sb3);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("C. 精确匹配条件不得退化为模糊");
        System.out.println("=".repeat(96));

        DetectionQuery qc = new DetectionQuery();
        qc.setSeverity("high");
        String sc = segment(callBuild(svc, qc));
        System.out.println("  severity=high -> " + sc);
        check(sc.contains("severity = ?") && !sc.contains("severity LIKE"),
                "C1 等级是等值不是 LIKE（否则 HIGH 会匹配到 HIGH_RISK 之类）", sc);
        // 大小写归一：DTO 传小写也必须被转成大写再绑参，否则库里存的 'HIGH' 永远匹配不上
        wc(svc, qc);
        DetectionQuery qd = new DetectionQuery();
        qd.setStatus("confirmed");
        QueryWrapper<Detection> wd = callBuild(svc, qd);
        String sd = segment(wd);
        wd.getCustomSqlSegment();
        java.util.Collection<Object> vals = wd.getParamNameValuePairs().values();
        boolean hasUpper = vals.stream().anyMatch(v -> "CONFIRMED".equals(String.valueOf(v)));
        System.out.println("  status=confirmed 绑定值 -> " + vals);
        check(hasUpper, "C2 小写状态被归一成大写再绑参（否则库里永远查不到）", String.valueOf(vals));

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("D. 时间范围与非法输入");
        System.out.println("=".repeat(96));

        DetectionQuery qe = new DetectionQuery();
        qe.setStartTime("2026-12-01");
        qe.setEndTime("2026-12-31T23:59:59");
        String se = segment(callBuild(svc, qe));
        System.out.println("  时间范围 -> " + se);
        check(se.contains("created_at >= ?"), "D1 起始时间落到 >= ", se);
        check(se.contains("created_at <= ?"), "D2 结束时间落到 <= ", se);

        DetectionQuery qf = new DetectionQuery();
        qf.setStartTime("不是时间");
        String sf = segment(callBuild(svc, qf));
        System.out.println("  非法时间 -> " + (sf.isEmpty() ? "(空 WHERE，忽略该条件)" : sf));
        check(!sf.contains("created_at"), "D3 非法时间被忽略而不是报错或拼进 SQL", sf);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.printf("合计: PASS=%d FAIL=%d%n", pass, fail);
        System.out.println("=".repeat(96));
        if (fail > 0) {
            System.exit(1);
        }
    }

    private static void wc(DetectionService svc, DetectionQuery q) throws Exception {
        QueryWrapper<Detection> w = callBuild(svc, q);
        w.getCustomSqlSegment();
    }

    /**
     * 用**真实 Spring 请求上下文**驱动 DataScope.current()。
     *
     * <p>为什么不用反射写 ThreadLocal：DataScope 的身份来源是
     * {@code RequestContextHolder}，不是一个可直接 set 的字段。
     * 反射写内部状态只能证明"我以为它从那里读"，
     * 而这里走 MockHttpServletRequest + DataScopeHeaders.encode，
     * 与网关真实注入的路径完全一致（含中文百分号编码解码），
     * 顺带把"编码写头 → 解码比对"这条最容易出错的链路也验到了。
     */
    static final class DataScopeTestHelper {

        static void setUnrestricted() {
            RequestContextHolder.resetRequestAttributes();
        }

        /** 按单位层级造请求头；level=1 时只传 u1，level=4 时四个都传 */
        static void setScoped(int level, String u1, String u2, String u3, String u4) {
            MockHttpServletRequest req = new MockHttpServletRequest();
            // 角色不能给 ADMIN：ADMIN 会被 of() 直接判成 unrestricted，
            // 那样 B 组断言全部失去意义（不受限时本来就不裁剪，看起来"通过"）
            req.addHeader(DataScopeHeaders.USER_ROLE, "USER");
            if (level >= 1) {
                req.addHeader(DataScopeHeaders.UNITS.get(0), DataScopeHeaders.encode(u1));
            }
            if (level >= 2) {
                req.addHeader(DataScopeHeaders.UNITS.get(1), DataScopeHeaders.encode(u2));
            }
            if (level >= 3) {
                req.addHeader(DataScopeHeaders.UNITS.get(2), DataScopeHeaders.encode(u3));
            }
            if (level >= 4) {
                req.addHeader(DataScopeHeaders.UNITS.get(3), DataScopeHeaders.encode(u4));
            }
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        }

        /**
         * 断言辅助：当前解析出来的 scope 与预期层级一致。
         *
         * <p>这一步不能省。若请求上下文没生效，DataScope.current() 会返回
         * unrestricted()，于是"B2 一级裁剪"这条断言会因为 SQL 里没有 unit_level1
         * 而 FAIL —— 那是对的。但反过来，若某天 of() 的判级逻辑改了，
         * 我们会看到"没有 unit_level1"却不知道是判级错了还是上下文没设上。
         * 显式断言层级能把这两种原因分开。
         */
        static boolean levelIs(int expected) {
            return DataScope.current().getLevel() == expected;
        }
    }
}
