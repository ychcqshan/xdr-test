import java.lang.reflect.Method;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 网关 headSafe() 与 common DataScopeHeaders.encode() 的等价性对拍。
 *
 * <h3>为什么需要这份检查</h3>
 * 网关是 WebFlux 应用，**不能**依赖 common（common 带 spring-boot-starter-web，
 * 会让 Spring Cloud Gateway 检测到 MVC 在类路径上而启动失败），
 * 所以编码表达式在 JwtAuthFilter.headSafe() 里被复制了一份。
 * 这是本项目唯一一处刻意的重复实现——重复就必然有漂移风险：
 * 一边改了编码规则，另一边还在用旧规则，症状是"某些单位名能看到数据、某些看不到"，
 * 而且不会有任何报错。因此用反射把两边拉到同一个用例集上逐条比对。
 *
 * <h3>为什么用反射</h3>
 * headSafe 是 private static，改它的可见性只为测试不值得；
 * 反射拿到真实字节码，比复制一份"看起来一样"的实现更有说服力。
 *
 * 编译运行（classpath 用 Windows 分隔符，Git Bash 的 /tmp 与 java -cp 不通）：
 *   javac -encoding UTF-8 -cp "a;b" -d out scripts/HeadSafeEquivalenceCheck.java
 *   java -cp "a;b;out" HeadSafeEquivalenceCheck
 */
public class HeadSafeEquivalenceCheck {

    private static int pass = 0;
    private static int fail = 0;

    /** 覆盖：纯 ASCII、中文、混合、边界字符、URLEncoder 特殊字符 */
    private static final String[] CASES = {
            "GroupA", "A-B_C.1", "A B", "A+B", "100%", "100%安全",
            "某集团公司", "某数科公司", "A公司 B部门", "A+B公司",
            "研发中心（一部）", "全角：；（）", "中文 English 混合",
            "A\tB", "", "-", "a&b=c?d/e",
    };

    public static void main(String[] args) throws Exception {
        Class<?> gwFilter = Class.forName("com.xdr.gateway.filter.JwtAuthFilter");
        Method headSafe = gwFilter.getDeclaredMethod("headSafe", String.class);
        headSafe.setAccessible(true);

        Class<?> commonHeaders = Class.forName("com.xdr.common.datascope.DataScopeHeaders");
        Method encode = commonHeaders.getMethod("encode", String.class);

        System.out.println("[等价性] 网关 headSafe  vs  common encode");
        for (String c : CASES) {
            String gw = (String) headSafe.invoke(null, c);
            String cm = (String) encode.invoke(null, c);
            compare("用例 " + label(c), gw, cm);
        }

        // 额外守住一条不变式：无论走哪条分支，输出必须是纯 ASCII（或 null/空）
        System.out.println("\n[不变式] 编码结果必须是可写入头的 ASCII");
        for (String c : CASES) {
            String gw = (String) headSafe.invoke(null, c);
            boolean ok = gw == null || gw.isEmpty() || gw.chars().allMatch(ch -> ch >= 0x20 && ch <= 0x7E);
            record("headSafe 输出纯 ASCII: " + label(c), ok, gw);
        }

        // 与 JDK 表达式本身对齐，防止有人"优化"掉 replace("+","%20")
        System.out.println("\n[锚点] 编码分支与 JDK 表达式一致");
        for (String c : new String[] { "某 A", "A B", "中文 English 混合" }) {
            if (isPlainAscii(c)) {
                continue; // 快速路径不参与，单独在等价性里已覆盖
            }
            String expect = URLEncoder.encode(c, StandardCharsets.UTF_8).replace("+", "%20");
            compare("编码分支 " + label(c), (String) headSafe.invoke(null, c), expect);
        }

        System.out.println("\n通过 " + pass + " 项，失败 " + fail + " 项");
        if (fail > 0) {
            System.exit(1);
        }
    }

    /** 与两侧实现相同的快速路径判定，用于选择对拍分支 */
    private static boolean isPlainAscii(String v) {
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < 0x20 || c > 0x7E || c == '%') {
                return false;
            }
        }
        return true;
    }

    private static void compare(String name, String a, String b) {
        boolean ok = a == null ? b == null : a.equals(b);
        record(name, ok, ok ? a : ("gw=[" + a + "] common=[" + b + "]"));
    }

    private static void record(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("  [OK]   " + name + (detail == null ? "" : "  -> " + detail));
        } else {
            fail++;
            System.out.println("  [FAIL] " + name + "  " + detail);
        }
    }

    private static String label(String s) {
        if (s.isEmpty()) {
            return "(空串)";
        }
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c < 0x20) {
                sb.append(String.format("\\x%02X", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
