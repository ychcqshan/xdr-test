import com.xdr.gateway.filter.JwtAuthFilter;
import org.springframework.util.AntPathMatcher;

import java.lang.reflect.Method;

/**
 * 网关鉴权口径断言：用反射调真实的 JwtAuthFilter，而不是复制一份规则。
 *
 * 为什么必须用真类：agentOnly / agentIdMatchesPath 是安全边界，
 * 复制一份实现来测只能证明"我以为的规则"，一旦有人改了真类而忘了改副本，
 * 测试照样全绿——这种测试比没有测试更危险。
 *
 * 本轮修复的具体问题：/api/v1/assets/{agentId}/asset-user 曾放在 agentOnly 列表里，
 * 导致管理员在页面上保存终端登记必然 403（因为用户令牌不是 Agent 令牌）。
 * 但这个路径又不能完全放开，否则任何探针都能改别人的登记信息。
 * 所以正确形态是：**不**在 agentOnly 里（两种令牌都放行），
 * 但仍受 agentIdMatchesPath 约束（探针只能写自己）。
 */
public class GatewayAuthzCheck {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        // 只调两个纯函数式私有方法，不触发任何构造逻辑，所以直接绕过构造器分配实例。
        // 用 Unsafe.allocateInstance 而不是 new：构造器需要 ReactiveStringRedisTemplate
        // 等运行时依赖，为了测两个路径判定函数去搭一整套 Spring 环境不值得。
        JwtAuthFilter filter = allocate(JwtAuthFilter.class);
        // antPathMatcher 是 final 字段且内联初始化，allocateInstance 会跳过初始化，
        // 必须手动补上，否则被测方法内部 NPE（那会看起来像"规则写错了"）。
        java.lang.reflect.Field apm = JwtAuthFilter.class.getDeclaredField("antPathMatcher");
        apm.setAccessible(true);
        apm.set(filter, new AntPathMatcher());

        Method isAgentOnly = JwtAuthFilter.class.getDeclaredMethod("isAgentOnlyPath",
                org.springframework.http.HttpMethod.class, String.class);
        isAgentOnly.setAccessible(true);
        Method matchesPath = JwtAuthFilter.class.getDeclaredMethod("agentIdMatchesPath", String.class, String.class);
        matchesPath.setAccessible(true);

        String assetUserPath = "/api/v1/assets/AGENT-AAA/asset-user";

        // 1. asset-user 不能是 agentOnly：否则用户令牌保存会被 403
        boolean agentOnly = (boolean) isAgentOnly.invoke(filter, org.springframework.http.HttpMethod.POST, assetUserPath);
        check("asset-user 不在 agentOnly 列表（用户令牌可写）", !agentOnly,
                "若为 true，管理员从页面保存必然 403");

        // 2. 但它仍受 agentIdMatchesPath 约束：探针只能写自己
        boolean self = (boolean) matchesPath.invoke(filter, assetUserPath, "AGENT-AAA");
        check("探针写自己通过 agentIdMatchesPath", self, "探针无法上报自己的登记信息");

        boolean other = (boolean) matchesPath.invoke(filter, "/api/v1/assets/AGENT-BBB/asset-user", "AGENT-AAA");
        check("探针写他人被 agentIdMatchesPath 拒绝", !other, "越权写入未被拦截");

        // 3. 真正的 agentOnly 路径必须保持 agentOnly（回归：别把安全边界改松了）
        String[] mustBeAgentOnly = {
                "/api/v1/heartbeat",
                "/api/v1/events",
                "/api/v1/baselines/snapshot/x/y",
                "/api/v1/compliance/results",
                "/api/v1/upgrades/tasks/status",
        };
        for (String p : mustBeAgentOnly) {
            boolean r = (boolean) isAgentOnly.invoke(filter, org.springframework.http.HttpMethod.POST, p);
            check("agentOnly 保持: " + p, r, "该路径被放开，用户令牌也能调用");
        }

        // 4. 普通业务路径不得被判为 agentOnly
        //    注意 policies/effective/{agentId} 是探针专用（GET，按 agentId 取生效策略），
        //    管理页面不读它、而是读别的运维接口。把它列为"应放开"是写测试时的想当然，
        //    真放开了反而会让用户令牌能拉任意终端的策略内容。
        String[] mustNotBeAgentOnly = {
                "/api/v1/assets",
                "/api/v1/insight/chat/sessions",
                "/api/v1/assets/AGENT-AAA/details",
        };
        for (String p : mustNotBeAgentOnly) {
            boolean r = (boolean) isAgentOnly.invoke(filter, org.springframework.http.HttpMethod.GET, p);
            check("非 agentOnly: " + p, !r, "普通业务接口被误判为仅探针可调用");
        }

        // 5. 路径越权校验不能漏：policies 侧也要能正确区分
        check("policies/effective 写自己通过",
                (boolean) matchesPath.invoke(filter, "/api/v1/policies/effective/AGENT-AAA", "AGENT-AAA"), "");
        check("policies/effective 写他人被拒",
                !(boolean) matchesPath.invoke(filter, "/api/v1/policies/effective/AGENT-BBB", "AGENT-AAA"), "");

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean cond, String hint) {
        if (cond) {
            passed++;
            System.out.println("  [OK] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name + (hint.isEmpty() ? "" : "  <- " + hint));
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
