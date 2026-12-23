import com.xdr.threat.dto.AlertQuery;
import com.xdr.threat.service.AlertService;

import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.web.client.RestTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * 验证 RestTemplate 传 String 与传 URI 在**中文查询参数**上的行为差异，
 * 以及 AlertService.resolveUnitAgents 用的是正确的那一种。
 *
 * <h3>为什么必须用真实 RestTemplate 而不能只看源码</h3>
 * 这个缺陷的根因在 Spring 的 UriTemplateHandler：它对 String 入参做变量展开，
 * 展开时把 `%` 当作需要转义的普通字符。源码里 `URLEncoder.encode(...)` 看着完全正确，
 * 只有真发一次请求才会暴露。而暴露出来的现象也不是异常，是"返回空列表"。
 *
 * <h3>为什么两段都要测</h3>
 * 只测"修复生效"（中文单位能反查出终端）不够：如果哪天有人把 URL 换成一个
 * 不含中文的字段来"验证"，照样能通过。第 A、B 段的差异断言才是防漂移的那道闸。
 *
 * 运行：
 *   javac -encoding UTF-8 -cp "xdr-server/threat-service/target/classes;$(cat cp)" \
 *         -d artifacts/dscheck scripts/RestTemplateUriCheck.java
 *   java -cp "artifacts/dscheck;xdr-server/threat-service/target/classes;$(cat cp)" \
 *        RestTemplateUriCheck
 */
public class RestTemplateUriCheck {

    private static int pass = 0;
    private static int fail = 0;
    private static int skip = 0;

    private static final String ASSET = "http://localhost:8002";

    public static void main(String[] args) throws Exception {
        System.out.println("=".repeat(62));
        System.out.println("RestTemplate String vs URI 编码校验");
        System.out.println("=".repeat(62));

        RestTemplate rt;
        try {
            SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
            f.setConnectTimeout(3000);
            f.setReadTimeout(5000);
            rt = new RestTemplate(f);
            // 先探活，服务没起就整体跳过，不要伪装成"通过"
            rt.getForObject(java.net.URI.create(ASSET + "/api/v1/assets?page=1&size=1"), Map.class);
        } catch (Exception e) {
            System.out.println("[SKIP] 资产服务不可达：" + e);
            System.out.println("跳过全部用例（服务未启动不算失败，但也不算通过）");
            return;
        }

        // 找一个真实的中文单位名，不硬编码本地数据
        String unit = findChineseUnit(rt);
        if (unit == null) {
            System.out.println("[SKIP] 本地资产没有登记中文单位的终端");
            return;
        }
        System.out.println("样本单位（真实资产数据）：" + unit + "\n");

        // ---- A. String 传法：中文必须命中不了（缺陷可复现）----
        System.out.println("[A] getForObject(String, ...) —— 双重编码");
        List<?> byString = agentsByUnit(rt, unit, false);
        System.out.println("    结果：" + byString);
        check(byString.isEmpty(),
                "A1 String 传法命中 0 条（%被二次编码成%25，下游拿到字面量）");

        // ---- B. URI 传法：中文必须命中 ----
        System.out.println("\n[B] getForObject(URI, ...) —— 不二次编码");
        List<?> byUri = agentsByUnit(rt, unit, true);
        System.out.println("    结果：" + byUri);
        check(!byUri.isEmpty(), "B1 URI 传法命中终端  " + byUri.size() + " 台");

        // ---- C. 差异断言：这才是防漂移的核心 ----
        System.out.println("\n[C] 两种传法必须有差异");
        check(byString.size() != byUri.size(),
                "C1 同一 URL 两种传法结果不同（差异=" + byUri.size() + " vs " + byString.size() + "）");

        // ---- D. ASCII 参数不受影响（说明修复没有引入回归）----
        System.out.println("\n[D] ASCII 参数两种传法应一致");
        String asciiUnit = "AGENT";
        List<?> asciiString = agentsByUnit(rt, asciiUnit, false);
        List<?> asciiUri = agentsByUnit(rt, asciiUnit, true);
        check(asciiString.size() == asciiUri.size(),
                "D1 ASCII 参数结果一致（" + asciiString.size() + " vs " + asciiUri.size() + "）");

        // ---- E. 真实业务方法：resolveUnitAgents 必须用对写法 ----
        System.out.println("\n[E] 真实 AlertService.resolveUnitAgents");
        AlertService svc = (AlertService) newInstanceWithoutCtor();
        setField(svc, "assetServiceUrl", ASSET);
        setField(svc, "restTemplate", rt);
        // 内联初始化的 final 字段会被 Unsafe.allocateInstance 跳过，必须手动补
        setField(svc, "unitAgentsCache",
                new java.util.concurrent.ConcurrentHashMap<String, List<String>>());
        setField(svc, "unitAgentsCacheAt",
                new java.util.concurrent.ConcurrentHashMap<String, Long>());

        AlertQuery q = new AlertQuery();
        q.setUnit(unit);
        Method m = AlertService.class.getDeclaredMethod("resolveUnitAgents", AlertQuery.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> resolved = (List<String>) m.invoke(svc, q);
        System.out.println("    反查到：" + resolved);
        check(!resolved.isEmpty(),
                "E1 中文单位能反查出终端（修复生效，非空即通过）");

        // ---- F. 没有单位条件时不该白跑跨服务调用 ----
        System.out.println("\n[F] 无单位条件时的短路");
        AlertQuery q2 = new AlertQuery();
        @SuppressWarnings("unchecked")
        List<String> none = (List<String>) m.invoke(svc, q2);
        check(none.isEmpty(), "F1 无 unit 时返回空表（不发跨服务请求）");

        System.out.println("\n" + "=".repeat(62));
        System.out.printf("通过 %d / 失败 %d / 跳过 %d%n", pass, fail, skip);
        System.out.println("=".repeat(62));
        if (fail > 0) {
            System.exit(1);
        }
    }

    /** 从真实资产数据里找一个中文单位，避免脚本依赖本地造的数据 */
    private static String findChineseUnit(RestTemplate rt) {
        try {
            Map<?, ?> resp = rt.getForObject(
                    java.net.URI.create(ASSET + "/api/v1/assets?page=1&size=100"), Map.class);
            Object data = resp == null ? null : resp.get("data");
            if (!(data instanceof Map<?, ?> dm)) {
                return null;
            }
            Object recs = dm.get("records");
            if (!(recs instanceof List<?> list)) {
                return null;
            }
            for (Object o : list) {
                if (o instanceof Map<?, ?> r) {
                    Object u = r.get("unitLevel1");
                    if (u != null && hasChinese(String.valueOf(u))) {
                        return String.valueOf(u);
                    }
                }
            }
        } catch (Exception ignored) {
            // 取不到样本走 SKIP，不报失败
        }
        return null;
    }

    private static boolean hasChinese(String s) {
        for (char c : s.toCharArray()) {
            if (c >= 0x4e00 && c <= 0x9fff) {
                return true;
            }
        }
        return false;
    }

    private static List<?> agentsByUnit(RestTemplate rt, String unit, boolean asUri) {
        String url = ASSET + "/api/v1/assets/internal/agents/by-unit?unit="
                + java.net.URLEncoder.encode(unit, java.nio.charset.StandardCharsets.UTF_8);
        Map<?, ?> resp = asUri
                ? rt.getForObject(java.net.URI.create(url), Map.class)
                : rt.getForObject(url, Map.class);
        Object data = resp == null ? null : resp.get("data");
        return data instanceof List<?> l ? l : List.of();
    }

    private static void check(boolean cond, String name) {
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + name);
        } else {
            fail++;
            System.out.println("  [FAIL] " + name);
        }
    }

    private static Object newInstanceWithoutCtor() throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object u = f.get(null);
        return u.getClass().getMethod("allocateInstance", Class.class)
                .invoke(u, AlertService.class);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    f.setAccessible(true);
                    f.set(target, value);
                    return;
                }
            }
            c = c.getSuperclass();
        }
        throw new IllegalStateException("字段不存在: " + name);
    }
}
