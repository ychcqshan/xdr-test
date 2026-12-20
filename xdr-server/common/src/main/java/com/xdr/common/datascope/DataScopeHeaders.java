package com.xdr.common.datascope;

import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 身份头名称与编解码。
 *
 * <h3>为什么需要编码</h3>
 * 单位名是中文（线上实测 {@code 某集团公司 / 某数科公司}），而 HTTP 头按规范只允许
 * 可见 ASCII。项目最初的实现是把 JWT 里的中文字符串**原样**写进
 * {@code X-User-Unit1}，链路两端各按自己的默认字符集处理：
 * <pre>
 * 网关(Netty，UTF-8 字节写出) → Tomcat 按 ISO-8859-1 解码 → 得到 "æŸæé›†å›¢å…¬å¸"
 * </pre>
 * 结果 {@link DataScope#allows} 拿乱码去比数据库里的真值，必然不相等，
 * 于是所有非 ADMIN 用户都被裁成空——不是"看不到某些数据"，而是整个列表空白。
 *
 * <h3>为什么不能用 Tomcat 的 relaxed 开关解决</h3>
 * {@code server.tomcat.relaxed-query-chars} 只作用于 URL 查询串，不管请求头；
 * 请求头的编码是 Servlet 规范的固定行为，没有配置项可改。所以只能自己编码：
 * 写头的一方做百分号编码，读头的一方解码，中间链路全程只有 ASCII。
 *
 * <h3>为什么编码用 JDK 的 URLEncoder，解码却是自己写的</h3>
 * {@code URLEncoder} 是 {@code application/x-www-form-urlencoded} 语义，
 * 会把空格编成 {@code +}，而 {@code URLDecoder} 会把所有 {@code +} 还原成空格。
 * 偏偏 {@code +} 是合法的 ASCII 头字符，纯 ASCII 的单位名（如 {@code A+B公司}）
 * 按下面的快速路径原样透传，解码时就会被悄悄改成 {@code A B公司}。
 * 因此编码后用 {@code + → %20} 归一，解码只认 {@code %XX}、不碰 {@code +}。
 * 编码那一侧保持成一行 JDK 表达式，是为了让网关可以**逐字复制**同一表达式——
 * 网关是 WebFlux 应用，不能依赖 common（common 带 spring-boot-starter-web，
 * 会让 Spring Cloud Gateway 因 MVC 在类路径上而启动失败），这一行是唯一的重复点。
 *
 * <h3>快速路径：纯 ASCII 不改写</h3>
 * 旧版本写出的头（以及手工调试、服务间透传）都是纯 ASCII 原值。
 * 若给定字符都在可打印 ASCII 范围内且不含 {@code %}（不构成编码序列），直接原样返回，
 * 保证升级前后对 ASCII 单位名、用户名、角色名的行为完全一致，改为编码只影响真正需要它的中文值。
 */
public final class DataScopeHeaders {

    public static final String USER_ID = "X-User-Id";
    public static final String USER_NAME = "X-User-Name";
    public static final String USER_ROLE = "X-User-Role";
    public static final String DEPT = "X-User-Dept";

    /** 与网关 {@code JwtAuthFilter}、{@link DataScopeHeaderInterceptor} 必须保持一致 */
    public static final List<String> UNITS = List.of(
            "X-User-Unit1", "X-User-Unit2", "X-User-Unit3", "X-User-Unit4");

    public static final List<String> ALL = List.of(
            USER_ID, USER_NAME, USER_ROLE,
            "X-User-Unit1", "X-User-Unit2", "X-User-Unit3", "X-User-Unit4", DEPT);

    private DataScopeHeaders() {
    }

    /**
     * 写入请求头前调用。纯 ASCII 原样返回，其余做 UTF-8 百分号编码。
     *
     * <p>网关需复制同一表达式：{@code URLEncoder.encode(v, UTF_8).replace("+", "%20")}
     */
    public static String encode(String raw) {
        if (!StringUtils.hasText(raw) || isPlainAscii(raw)) {
            return raw;
        }
        return URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 读取请求头后调用。不把 {@code +} 当空格，非法编码序列原样保留。 */
    public static String decode(String header) {
        if (header == null || header.indexOf('%') < 0) {
            return header;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(header.length());
        for (int i = 0; i < header.length(); ) {
            char c = header.charAt(i);
            int hi = i + 2 < header.length() ? hex(header.charAt(i + 1)) : -1;
            int lo = i + 2 < header.length() ? hex(header.charAt(i + 2)) : -1;
            if (c == '%' && hi >= 0 && lo >= 0) {
                out.write((hi << 4) | lo);
                i += 3;
            } else if (c <= 0xFF) {
                // 头里的非编码字符按单字节原样透传（Tomcat 已按 ISO-8859-1 解过）
                out.write(c);
                i++;
            } else {
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                out.write(bytes, 0, bytes.length);
                i++;
            }
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 可打印 ASCII 且不含 % —— 既不会破坏头，也不会被误当成编码序列 */
    private static boolean isPlainAscii(String v) {
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < 0x20 || c > 0x7E || c == '%') {
                return false;
            }
        }
        return true;
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        return -1;
    }
}
