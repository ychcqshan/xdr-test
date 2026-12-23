import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.xdr.threat.dto.AlertQuery;
import com.xdr.threat.model.Alert;
import com.xdr.threat.service.AlertService;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.LocalDateTime;

/**
 * 用**真实 MyBatis-Plus** 验证告警筛选条件生成的 SQL 是否正确。
 *
 * <h3>为什么不能用 sqlite 等价实现替代</h3>
 * 本次新增的条件里有一个只有框架才知道答案的问题：
 * {@code query.and(w -> w.like(...).or().like(...))} 到底会不会加上括号？
 * 如果**不会**，生成的 SQL 就是
 * {@code ... AND level = ? AND title LIKE ? OR description LIKE ? OR ...}，
 * 而 SQL 的 AND 优先级高于 OR，实际语义变成
 * {@code (level=? AND title LIKE ?) OR description LIKE ? OR ...} ——
 * 等级、状态、单位裁剪全部被旁路，列表会返回大量不符合条件的行，
 * 而且**不会报任何错**。等价实现只能证明"我以为 MP 会加括号"，
 * 证明不了它真的加了。所以这里直接调用生产代码 {@code AlertService.buildQuery}
 * 并打印它生成的真实 SQL 片段。
 *
 * <h3>为什么用反射构造 AlertService</h3>
 * buildQuery 不触碰任何字段，但 AlertService 是 @RequiredArgsConstructor，
 * 构造器有 4 个参数。这里传 null 即可——buildQuery 里没有用到 mapper/restTemplate。
 * 改构造器签名不会让本检查失效（用无参构造兜底会失败，但那时编译期就报错，属可接受）。
 *
 * 编译运行（classpath 必须用 Windows 分号分隔，Git Bash 的 /tmp 与 java -cp 不通）：
 *   mvn -q -o -pl common,threat-service compile
 *   mvn -q -o -pl threat-service dependency:build-classpath -Dmdep.outputFile=cp.txt
 *   javac -encoding UTF-8 -cp "threat-service/target/classes;$(cat threat-service/cp.txt)" \
 *         -d artifacts/qcheck scripts/AlertQuerySqlCheck.java
 *   java -cp "threat-service/target/classes;$(cat threat-service/cp.txt);artifacts/qcheck" AlertQuerySqlCheck
 */
public class AlertQuerySqlCheck {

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

    /** 取真实的 AlertService 实例（buildQuery 不依赖任何注入字段） */
    private static AlertService newService() throws Exception {
        for (Constructor<?> c : AlertService.class.getDeclaredConstructors()) {
            if (c.getParameterCount() == 4) {
                c.setAccessible(true);
                return (AlertService) c.newInstance(null, null, null, null);
            }
        }
        throw new IllegalStateException("未找到 4 参构造器，@RequiredArgsConstructor 的字段可能已变更");
    }

    private static Method buildQueryMethod() throws Exception {
        Method m = AlertService.class.getDeclaredMethod("buildQuery", AlertQuery.class);
        m.setAccessible(true);
        return m;
    }

    /** 生成 WHERE 片段（MyBatis-Plus 的 customSqlSegment 已含 AND 前缀） */
    @SuppressWarnings("unchecked")
    private static String segment(AlertService svc, Method m, AlertQuery q) throws Exception {
        QueryWrapper<Alert> w = (QueryWrapper<Alert>) m.invoke(svc, q);
        // getCustomSqlSegment() 返回形如 " WHERE (level = #{...} AND ...)"，
        // 占位符形式对"结构"判断无影响，但为了让输出可读，统一成 ?
        return w.getCustomSqlSegment()
                .replaceAll("#\\{[^}]*}", "?")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** 参数值列表，用于确认值确实被绑定而不是拼进 SQL */
    @SuppressWarnings("unchecked")
    private static java.util.List<Object> params(AlertService svc, Method m, AlertQuery q) throws Exception {
        QueryWrapper<Alert> w = (QueryWrapper<Alert>) m.invoke(svc, q);
        // 关键：MP 的条件值是**惰性**求值的（appendSqlSegments 里传的是
        // () -> formatParam(...)），只有真正生成 SQL 片段时才把值写进
        // paramNameValuePairs。直接读会得到空 Map —— 这不代表"没绑定"，
        // 只代表"还没算"。这里先materialize一次再读。
        w.getCustomSqlSegment();
        return w.getParamNameValuePairs().values().stream().map(x -> (Object) x).toList();
    }

    /** 数括号：返回 [开括号数, 闭括号数]，成对才说明分组生效 */
    private static int[] parens(String sql) {
        int open = 0;
        int close = 0;
        for (char c : sql.toCharArray()) {
            if (c == '(') {
                open++;
            } else if (c == ')') {
                close++;
            }
        }
        return new int[] { open, close };
    }

    public static void main(String[] args) throws Exception {
        AlertService svc = newService();
        Method build = buildQueryMethod();

        System.out.println("=".repeat(96));
        System.out.println("A. 括号分组：关键词/单位模糊条件必须自成一组");
        System.out.println("=".repeat(96));

        // --- A1: 仅关键词 ---
        AlertQuery q1 = new AlertQuery();
        q1.setKeyword("PowerShell");
        String s1 = segment(svc, build, q1);
        System.out.println("  仅关键词 -> " + s1);
        // MP 的 and(consumer) 必须产出 "(title LIKE ? OR ...)" 这样带括号的一组
        check(s1.contains("(") && s1.contains(")"),
                "A1 仅关键词时条件带括号分组", s1);
        check(parens(s1)[0] == parens(s1)[1] && parens(s1)[0] > 0,
                "A1 括号成对", "open=" + parens(s1)[0] + " close=" + parens(s1)[1]);
        check(s1.toUpperCase().contains("OR"),
                "A1 关键词组内是 OR 并集", s1);

        // --- A2: 关键词 + 等级（核心风险点）---
        AlertQuery q2 = new AlertQuery();
        q2.setLevel("CRITICAL");
        q2.setStatus("NEW");
        q2.setKeyword("PowerShell");
        String s2 = segment(svc, build, q2);
        System.out.println("  等级+状态+关键词 -> " + s2);
        // 期望形态：WHERE (level = ? AND status = ? AND (title LIKE ? OR ...))
        // 也就是关键词的 OR 必须被一层括号圈住，不能与 level/status 平铺
        check(s2.contains("level = ?"), "A2 包含等级条件", s2);
        check(s2.contains("status = ?"), "A2 包含状态条件", s2);
        // 关键断言：第一个 OR 必须出现在 level 条件之后的括号内。
        // 做法——去掉所有括号后如果出现 "level = ? AND status = ? AND title LIKE ? OR"，
        // 说明分组丢失（OR 与 AND 平铺）。这里用括号深度检查更稳。
        check(orDepthOk(s2), "A2 OR 全部位于分组括号内（未被 level/status 旁路）", s2);

        // --- A3: 关键词 + 单位模糊 + 时间范围 ---
        AlertQuery q3 = new AlertQuery();
        q3.setLevel("HIGH");
        q3.setKeyword("mimikatz");
        q3.setUnit("北京");
        q3.setIpAddress("192.168");
        q3.setStartTime(LocalDateTime.of(2026, 12, 1, 0, 0, 0));
        q3.setEndTime(LocalDateTime.of(2026, 12, 31, 23, 59, 59));
        String s3 = segment(svc, build, q3);
        System.out.println("  全条件 -> " + s3);
        check(parens(s3)[0] == parens(s3)[1], "A3 括号成对", s3);
        check(orDepthOk(s3), "A3 多个 OR 组互不串扰", s3);
        check(s3.contains("ip_address LIKE"), "A3 IP 走 LIKE（支持网段）", s3);
        check(s3.contains("created_at >=") && s3.contains("created_at <="),
                "A3 时间上下界都生效", s3);

        // --- A4: 空条件不得产生任何 WHERE ---
        AlertQuery q4 = new AlertQuery();
        String s4 = segment(svc, build, q4);
        System.out.println("  空条件 -> '" + s4 + "'");
        check(s4.isEmpty() || s4.equalsIgnoreCase("WHERE") || !s4.contains("="),
                "A4 无条件时不生成条件片段", s4);

        // --- A5: 空串与空白不应被当成条件（前端会传空串）---
        AlertQuery q5 = new AlertQuery();
        q5.setLevel("");
        q5.setStatus("   ");
        q5.setKeyword("  ");
        q5.setUnit("");
        String s5 = segment(svc, build, q5);
        System.out.println("  空串/空白 -> '" + s5 + "'");
        check(!s5.contains("level") && !s5.contains("status") && !s5.contains("title"),
                "A5 空串与纯空白条件被忽略", s5);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("B. 值绑定：条件值必须走参数绑定，不得拼进 SQL");
        System.out.println("=".repeat(96));

        AlertQuery q6 = new AlertQuery();
        // 典型的注入尝试：如果值被拼进 SQL，这里会变成 "title LIKE '%' OR 1=1 --%'"
        q6.setKeyword("' OR 1=1 --");
        q6.setUnit("x'; DROP TABLE alert; --");
        String s6 = segment(svc, build, q6);
        System.out.println("  注入样本 -> " + s6);
        check(!s6.contains("1=1"), "B1 关键词里的 1=1 未进入 SQL 文本", s6);
        check(!s6.contains("DROP"), "B2 单位里的 DROP 未进入 SQL 文本", s6);
        check(s6.contains("title LIKE ?") || s6.contains("title LIKE ?"),
                "B3 值以占位符形式出现", s6);

        var ps = params(svc, build, q6);
        boolean bound = ps.stream().anyMatch(v -> String.valueOf(v).contains("1=1"))
                && ps.stream().anyMatch(v -> String.valueOf(v).contains("DROP"));
        check(bound, "B4 恶意值全部落在参数列表里（被绑定而非拼接）",
                "params=" + ps);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("C. 时间范围边界");
        System.out.println("=".repeat(96));

        // --- C1: 起止倒挂应自动交换，而不是报错或产生空结果 ---
        AlertQuery q7 = new AlertQuery();
        q7.setStartTime(LocalDateTime.of(2026, 12, 31, 0, 0, 0));
        q7.setEndTime(LocalDateTime.of(2026, 12, 1, 0, 0, 0));
        String s7 = segment(svc, build, q7);
        var p7 = params(svc, build, q7);
        System.out.println("  倒挂时间 -> " + s7 + " params=" + p7);
        check(s7.contains("created_at >=") && s7.contains("created_at <="),
                "C1 倒挂时两个边界都保留", s7);
        // 交换后：>= 应当是较早的 12-01，<= 应当是较晚的 12-31。
        // 不能假设参数顺序 —— MP 内部是 HashMap，取值顺序与书写顺序无关，
        // 所以按时间先后来判断：参数里较早的那个必须来源于 startTime（12-01）。
        var times = p7.stream().filter(v -> v instanceof LocalDateTime)
                .map(v -> (LocalDateTime) v).sorted().toList();
        check(times.size() == 2, "C2 两个时间参数都被绑定", "times=" + times);
        check(times.size() == 2
                        && times.get(0).equals(LocalDateTime.of(2026, 12, 1, 0, 0, 0))
                        && times.get(1).equals(LocalDateTime.of(2026, 12, 31, 0, 0, 0)),
                "C2 倒挂被交换为 起<=止（12-01 作下界、12-31 作上界）", "times=" + times);

        // --- C3: 只给下界（"最近三天有新告警"这类查询）---
        AlertQuery q8 = new AlertQuery();
        q8.setStartTime(LocalDateTime.of(2026, 12, 20, 0, 0, 0));
        String s8 = segment(svc, build, q8);
        check(s8.contains("created_at >=") && !s8.contains("created_at <="),
                "C3 仅下界时只生成 >=", s8);

        // --- C4: 只给上界 ---
        AlertQuery q9 = new AlertQuery();
        q9.setEndTime(LocalDateTime.of(2026, 12, 20, 0, 0, 0));
        String s9 = segment(svc, build, q9);
        check(!s9.contains("created_at >=") && s9.contains("created_at <="),
                "C4 仅上界时只生成 <=", s9);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("D. 与组织裁剪的组合（顺序与语义）");
        System.out.println("=".repeat(96));

        // 模拟：用户条件 + 裁剪同时存在，确认裁剪是 AND 而不是被 OR 吃掉。
        // 这里通过反射调用私有的 applyDataScope 无法脱离请求上下文（DataScope.current()
        // 无请求时返回 unrestricted），故只断言"用户条件自身分组正确"——
        // 裁剪的正确性由 datascope_sql_test.py 与 authz_hardening_test.py 覆盖。
        AlertQuery q10 = new AlertQuery();
        q10.setKeyword("test");
        q10.setUnit("集团");
        String s10 = segment(svc, build, q10);
        System.out.println("  两个模糊组 -> " + s10);
        // 期望形态：WHERE ( (title LIKE ? OR ...) AND (unit_level1 LIKE ? OR ...) )
        // 即外层 1 组（MP 自身的 WHERE 包装）+ 内部 2 组（两个模糊条件各一组）= 3 组括号。
        // 若只有 2 组，说明两个模糊条件被 AND 平铺、其中一组没括号 —— OR 会外溢；
        // 若只有 1 组，说明两组都没括号，等于所有 OR 全部平铺，最坏情况。
        check(parens(s10)[0] == 3 && parens(s10)[1] == 3,
                "D1 两个模糊条件各成一括号组（外层1+内部2=3组）",
                "括号 " + parens(s10)[0] + " 组");
        check(orDepthOk(s10), "D2 两个模糊组的 OR 均未外溢到顶层", s10);

        System.out.println();
        System.out.println("=".repeat(96));
        System.out.println("通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.out.println("!! 存在失败项");
            System.exit(1);
        }
        System.out.println("全部通过：分组括号、值绑定、时间边界、空条件四类行为符合预期");
    }

    /**
     * 检查所有 OR 是否都被裹在**条件自身的**括号组里。
     *
     * <h3>为什么门槛是 depth >= 2 而不是 depth >= 1</h3>
     * MyBatis-Plus 永远把整个条件包一层括号，产出 {@code WHERE ( ... )}。
     * 于是即使分组完全丢失，SQL 也是
     * {@code WHERE (level = ? AND status = ? AND title LIKE ? OR description LIKE ?)}——
     * 所有 OR 都"在括号内"（depth=1），按 depth>=1 判断会得出"安全"的结论，
     * 而它的真实语义是 {@code (level AND status AND title) OR description}，
     * 只要 description 命中就返回，等级、状态、单位裁剪全部失效。
     *
     * 这个 bug 是本校验器**反向验证**时暴露的：故意把 and(...) 改成 or() 后，
     * 旧版仍报 PASS。因此门槛定为 2：OR 必须比 MP 的外层包装更深一层，
     * 才算真正落在自己的条件组里。
     */
    private static boolean orDepthOk(String sql) {
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth < 0) {
                    return false; // 括号不配对
                }
            } else if ((c == 'O' || c == 'o')) {
                String tail = sql.substring(i, Math.min(i + 2, sql.length())).toUpperCase();
                boolean isOrKeyword = tail.equals("OR")
                        && (i == 0 || !Character.isLetterOrDigit(sql.charAt(i - 1)))
                        && (i + 2 >= sql.length()
                                || !Character.isLetterOrDigit(sql.charAt(i + 2)));
                if (isOrKeyword && depth < 2) {
                    return false; // OR 落在顶层（或仅被 MP 外层包装），分组已丢失
                }
            }
        }
        return depth == 0;
    }
}
