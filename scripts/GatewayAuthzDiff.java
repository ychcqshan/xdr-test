import com.xdr.gateway.filter.JwtAuthFilter;
import org.springframework.http.HttpMethod;
import org.springframework.util.AntPathMatcher;

import java.lang.reflect.Method;

/**
 * 对照实验：证明新断言在旧代码上确实会变红。
 *
 * <p>为什么需要它：一个新写的断言如果在旧代码上也是绿的，说明它根本没触及缺陷，
 * 只是给已有结论又包了一层"通过"。这次缺陷的根源恰恰就是"只断言半个侧面"，
 * 所以不能再用同样方式验证。
 *
 * <p>做法：不复制规则，而是反射调<b>真实</b>的 isAgentOnlyPath / isSharedPath，
 * 再分别按新旧两套公式求值，逐格对比。
 * <ul>
 *   <li>旧公式（git HEAD 的 JwtAuthFilter:121）：{@code allowed = (agentToken == isAgentOnlyPath)}</li>
 *   <li>新公式（本轮的 pathAllows）：{@code agentToken ? (agentOnly || shared) : !agentOnly}</li>
 * </ul>
 */
public class GatewayAuthzDiff {

    public static void main(String[] args) throws Exception {
        JwtAuthFilter filter = allocate(JwtAuthFilter.class);
        java.lang.reflect.Field apm = JwtAuthFilter.class.getDeclaredField("antPathMatcher");
        apm.setAccessible(true);
        apm.set(filter, new AntPathMatcher());

        Method isAgentOnly = JwtAuthFilter.class.getDeclaredMethod("isAgentOnlyPath", HttpMethod.class, String.class);
        isAgentOnly.setAccessible(true);
        Method isShared = JwtAuthFilter.class.getDeclaredMethod("isSharedPath", HttpMethod.class, String.class);
        isShared.setAccessible(true);
        Method pathAllows = JwtAuthFilter.class.getDeclaredMethod("pathAllows", boolean.class, HttpMethod.class, String.class);
        pathAllows.setAccessible(true);

        Object[][] cases = {
                // 探针与用户都该放行的 shared 路径 —— 本轮缺陷所在
                {true,  HttpMethod.POST, "/api/v1/assets/AGENT-AAA/asset-user", "放行"},
                {false, HttpMethod.POST, "/api/v1/assets/AGENT-AAA/asset-user", "放行"},
                // agent-only：探针放行、用户拒绝
                {true,  HttpMethod.POST, "/api/v1/heartbeat", "放行"},
                {false, HttpMethod.POST, "/api/v1/heartbeat", "拒绝"},
                {true,  HttpMethod.POST, "/api/v1/events", "放行"},
                {false, HttpMethod.POST, "/api/v1/events", "拒绝"},
                {true,  HttpMethod.GET,  "/api/v1/policies/effective/AGENT-AAA", "放行"},
                {false, HttpMethod.GET,  "/api/v1/policies/effective/AGENT-AAA", "拒绝"},
                // user-only：探针拒绝、用户放行
                {true,  HttpMethod.GET,  "/api/v1/assets", "拒绝"},
                {false, HttpMethod.GET,  "/api/v1/assets", "放行"},
                {true,  HttpMethod.POST, "/api/v1/assets", "拒绝"},
                {false, HttpMethod.POST, "/api/v1/assets", "放行"},
        };

        int regressions = 0;
        System.out.printf("%-6s %-6s %-46s %-8s %-8s%n", "令牌", "方法", "路径", "旧实现", "新实现");
        System.out.println("-".repeat(90));
        for (Object[] c : cases) {
            boolean agent = (boolean) c[0];
            HttpMethod m = (HttpMethod) c[1];
            String p = (String) c[2];
            String expect = (String) c[3];

            boolean agentOnly = (boolean) isAgentOnly.invoke(filter, m, p);
            boolean shared = (boolean) isShared.invoke(filter, m, p);

            // 旧实现：二态异或，等价于 allowed = (agentToken == agentOnlyPath)
            boolean oldAllowed = (agent == agentOnly);
            boolean newAllowed = (boolean) pathAllows.invoke(filter, agent, m, p);

            boolean expectAllowed = "放行".equals(expect);
            String mark = "";
            if (oldAllowed != expectAllowed && newAllowed == expectAllowed) {
                mark = "   <== 旧实现错误，本轮修复";
                regressions++;
            } else if (newAllowed != expectAllowed) {
                mark = "   <== 新实现也不对！";
            }
            System.out.printf("%-6s %-6s %-46s %-8s %-8s%s%n",
                    agent ? "Agent" : "User", m.name(), p,
                    oldAllowed ? "放行" : "拒绝", newAllowed ? "放行" : "拒绝", mark);
        }

        System.out.println("-".repeat(90));
        System.out.println("旧实现与预期不符、新实现已修正的格子数：" + regressions);
        if (regressions == 0) {
            System.out.println("警告：对照实验没有发现任何差异，说明新断言并未触及缺陷！");
            System.exit(1);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return (T) unsafe.allocateInstance(type);
    }
}
