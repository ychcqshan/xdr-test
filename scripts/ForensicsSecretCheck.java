import com.xdr.insight.client.InsightQueryClient;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 直接对真实的 InsightQueryClient.suspiciousOnly() 做判定验证。
 *
 * 为什么用反射而不是复制一份等价实现：复制实现只能证明"我以为的口径"，
 * 而这个方法的全部价值就在"只留可疑项"这一条上——口径写错的表现是
 * 模型看到 47 个正常内核模块而不是那 1 个 rootkit，最终答案会说"无异常"。
 * 这种错误不会抛异常，只能靠对真实代码做断言守住。
 *
 * 运行方式见文件末尾注释。
 */
public class ForensicsSecretCheck {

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

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> invokeSuspiciousOnly(Object raw, int limit) throws Exception {
        Method m = InsightQueryClient.class.getDeclaredMethod("suspiciousOnly", Object.class, int.class);
        m.setAccessible(true);
        return (List<Map<String, Object>>) m.invoke(null, raw, limit);
    }

    static Map<String, Object> item(String name, boolean suspicious) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("isSuspicious", suspicious);
        return m;
    }

    public static void main(String[] args) throws Exception {
        // ---- 1. 只保留可疑项 ----
        List<Map<String, Object>> modules = new ArrayList<>();
        modules.add(item("ext4", false));
        modules.add(item("diamorphine", true));
        modules.add(item("nf_conntrack", false));
        modules.add(item("hide_mod", true));
        List<Map<String, Object>> kept = invokeSuspiciousOnly(modules, 10);
        check("只保留可疑内核模块", kept.size() == 2);
        check("保留的是真可疑项", "diamorphine".equals(kept.get(0).get("name"))
                && "hide_mod".equals(kept.get(1).get("name")));

        // ---- 2. 全部正常时返回空（而不是返回原列表） ----
        List<Map<String, Object>> normal = new ArrayList<>();
        normal.add(item("ext4", false));
        normal.add(item("xfs", false));
        check("全是正常模块时返回空列表", invokeSuspiciousOnly(normal, 10).isEmpty());

        // ---- 3. 上限生效且保序（先出现的优先，便于与探针排序一致） ----
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(item("bad" + i, true));
        }
        List<Map<String, Object>> capped = invokeSuspiciousOnly(many, 10);
        check("上限 10 生效", capped.size() == 10);
        check("截断保序", "bad0".equals(capped.get(0).get("name"))
                && "bad9".equals(capped.get(9).get("name")));

        // ---- 4. null / 空 / 非列表输入不崩 ----
        check("null 输入返回空", invokeSuspiciousOnly(null, 10).isEmpty());
        check("空列表返回空", invokeSuspiciousOnly(new ArrayList<>(), 10).isEmpty());
        check("非列表输入返回空", invokeSuspiciousOnly("not-a-list", 10).isEmpty());

        // ---- 5. isSuspicious 缺失或非布尔时不得误判为可疑 ----
        Map<String, Object> noFlag = new LinkedHashMap<>();
        noFlag.put("name", "unknown");
        List<Map<String, Object>> mixed = new ArrayList<>();
        mixed.add(noFlag);
        Map<String, Object> stringFlag = new LinkedHashMap<>();
        stringFlag.put("name", "strflag");
        stringFlag.put("isSuspicious", "true"); // JSON 解析异常时可能是字符串
        mixed.add(stringFlag);
        check("缺失/非布尔 isSuspicious 不算可疑", invokeSuspiciousOnly(mixed, 10).isEmpty());

        System.out.println();
        System.out.println("pass=" + pass + " fail=" + fail);
        if (fail > 0) {
            System.exit(1);
        }
    }
}

/*
 运行方式（Git Bash 的 /tmp 与 java -cp 不互通，输出目录必须放工作区内）：

   cd xdr-server
   mvn -q -o -pl insight-service -am compile -DskipTests
   mvn -q -o -pl insight-service dependency:build-classpath -Dmdep.outputFile=cp.txt
   javac -encoding UTF-8 -cp "insight-service/target/classes;$(cat insight-service/cp.txt)" \
         -d ../artifacts/fcheck ../scripts/ForensicsSecretCheck.java
   java -cp "../artifacts/fcheck;insight-service/target/classes;$(cat insight-service/cp.txt)" \
        ForensicsSecretCheck
*/
