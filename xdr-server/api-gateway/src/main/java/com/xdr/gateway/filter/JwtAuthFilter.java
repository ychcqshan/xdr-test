package com.xdr.gateway.filter;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

@Slf4j
@Component
public class JwtAuthFilter implements GlobalFilter, Ordered {

    private static final String CLAIM_TOKEN_TYPE = "tokenType";
    private static final String TOKEN_TYPE_USER = "USER";
    private static final String TOKEN_TYPE_AGENT = "AGENT";
    private static final String TOKEN_TYPE_REFRESH = "REFRESH";
    private static final String HEADER_AGENT_ID = "X-Agent-Id";

    /** 组织层级头，网关注入前必须先清空，防止客户端伪造越权 */
    private static final List<String> UNIT_HEADERS = List.of(
            "X-User-Unit1", "X-User-Unit2", "X-User-Unit3", "X-User-Unit4", "X-User-Dept");

    /**
     * 黑名单查询的硬超时。
     *
     * Redis 掉线时 Lettuce 会一直等到命令超时，期间请求既不返回也不报错，
     * 表现为"整个平台转圈"——实测单请求挂到客户端超时（15s），并发一上来
     * 网关的事件线程与连接全被占满，连正常业务也一起不可用。
     * 这里限定 800ms，超时按"未拉黑"放行：JWT 签名仍然强校验，只是
     * 登出后立即失效这条能力在 Redis 恢复前暂时失效，属于可接受的降级。
     */
    private static final Duration BLACKLIST_TIMEOUT = Duration.ofMillis(800);

    @Value("${jwt.secret}")
    private String secret;

    @Value("#{'${jwt.exclude-paths}'.split(',')}")
    private List<String> excludePaths;

    private final AntPathMatcher antPathMatcher = new AntPathMatcher();
    private final ReactiveStringRedisTemplate redisTemplate;

    public JwtAuthFilter(ReactiveStringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        HttpMethod method = exchange.getRequest().getMethod();

        // CORS 预检请求不携带 Authorization，必须直接放行
        if (HttpMethod.OPTIONS.equals(method)) {
            return chain.filter(exchange);
        }

        // 白名单放行：仅登录、刷新与 Agent 首次注册
        for (String exclude : excludePaths) {
            if (antPathMatcher.match(exclude.trim(), path)) {
                return chain.filter(exchange);
            }
        }

        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return unauthorized(exchange);
        }

        String token = authHeader.substring(7);

        // 检查黑名单：超时或 Redis 不可用时按未拉黑放行，见 BLACKLIST_TIMEOUT 注释
        return redisTemplate.hasKey("token:blacklist:" + token)
                .timeout(BLACKLIST_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("黑名单校验失败，本次按未拉黑放行: {}", e.toString());
                    return Mono.just(false);
                })
                .flatMap(blacklisted -> {
                    if (Boolean.TRUE.equals(blacklisted)) {
                        return unauthorized(exchange);
                    }

                    try {
                        SecretKey key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret));
                        Claims claims = Jwts.parser()
                                .verifyWith(key)
                                .build()
                                .parseSignedClaims(token)
                                .getPayload();

                        String tokenType = resolveTokenType(claims);
                        if (tokenType == null) {
                            return unauthorized(exchange);
                        }
                        if (TOKEN_TYPE_REFRESH.equals(tokenType)) {
                            // RefreshToken 只能用于 /auth/refresh，不能访问业务接口
                            return unauthorized(exchange);
                        }

                        boolean agentToken = TOKEN_TYPE_AGENT.equals(tokenType);
                        boolean agentOnlyPath = isAgentOnlyPath(method, path);
                        if (agentToken != agentOnlyPath) {
                            return forbidden(exchange);
                        }

                        String subject = claims.getSubject();
                        if (subject == null || subject.isBlank()) {
                            return unauthorized(exchange);
                        }
                        if (agentToken) {
                            if (!subject.startsWith("AGENT-") || !agentIdMatchesPath(path, subject)) {
                                return forbidden(exchange);
                            }
                        }

                        ServerHttpRequest request = exchange.getRequest().mutate()
                                .headers(headers -> {
                                    // 先清除客户端可能伪造的身份头，再写入网关注入的可信值
                                    headers.remove("X-User-Id");
                                    headers.remove("X-User-Name");
                                    headers.remove("X-User-Role");
                                    headers.remove(HEADER_AGENT_ID);
                                    // 组织头同样必须先清，否则客户端可以直接自带
                                    // X-User-Unit1 把可见范围放大到全集团
                                    for (String h : UNIT_HEADERS) {
                                        headers.remove(h);
                                    }

                                    if (agentToken) {
                                        headers.set(HEADER_AGENT_ID, subject);
                                    } else {
                                        setIfPresent(headers, "X-User-Id", claims.get("userId", String.class));
                                        setIfPresent(headers, "X-User-Name", subject);
                                        setIfPresent(headers, "X-User-Role", claims.get("role", String.class));
                                        // 组织层级：下游据此裁剪数据范围。
                                        // 必须百分号编码：单位名是中文，而请求头只允许可见 ASCII，
                                        // 原样写入 UTF-8 字节会被 Tomcat 按 ISO-8859-1 解成乱码，
                                        // 下游比对必然失败 → 所有非管理员用户被裁成空。
                                        // 编码表达式与 common 的 DataScopeHeaders.encode 完全一致；
                                        // 网关是 WebFlux 应用，不能依赖 common（其带 spring-boot-starter-web，
                                        // 会让网关因 MVC 在类路径上而启动失败），故此处复制这一行。
                                        setIfPresent(headers, "X-User-Unit1", headSafe(claims.get("unit1", String.class)));
                                        setIfPresent(headers, "X-User-Unit2", headSafe(claims.get("unit2", String.class)));
                                        setIfPresent(headers, "X-User-Unit3", headSafe(claims.get("unit3", String.class)));
                                        setIfPresent(headers, "X-User-Unit4", headSafe(claims.get("unit4", String.class)));
                                        setIfPresent(headers, "X-User-Dept", headSafe(claims.get("dept", String.class)));
                                    }
                                })
                                .build();

                        return chain.filter(exchange.mutate().request(request).build());
                    } catch (Exception e) {
                        return unauthorized(exchange);
                    }
                });
    }

    private String resolveTokenType(Claims claims) {
        String tokenType = claims.get(CLAIM_TOKEN_TYPE, String.class);
        if (tokenType != null) {
            return tokenType;
        }
        // 兼容旧版用户 access token；RefreshToken 没有 role，不能被当作 access token 使用
        return claims.get("role", String.class) != null ? TOKEN_TYPE_USER : null;
    }

    private boolean isAgentOnlyPath(HttpMethod method, String path) {
        if (method == null) {
            return false;
        }
        String m = method.name();
        if ("POST".equals(m)) {
            // /api/v1/assets/{agentId}/asset-user 有两个合法调用方：
            //   - 探针自己上报登记信息（Agent 令牌）
            //   - 运维在网页上事后补填/修正（用户令牌）
            // 因此不能放进 agentOnly 列表（否则管理员从页面保存会被 403），
            // 只能靠下面的 agentIdMatchesPath 保证探针只能写自己。
            return antPathMatcher.match("/api/v1/heartbeat", path)
                    || antPathMatcher.match("/api/v1/events", path)
                    || antPathMatcher.match("/api/v1/baselines/snapshot/*/*", path)
                    || antPathMatcher.match("/api/v1/compliance/results", path)
                    // 探针自升级：回传任务状态（agentId 由网关注入的 X-Agent-Id 确定）
                    || antPathMatcher.match("/api/v1/upgrades/tasks/status", path);
        }
        if ("GET".equals(m)) {
            return antPathMatcher.match("/api/v1/policies/commands/pending/*", path)
                    || antPathMatcher.match("/api/v1/policies/effective/*", path)
                    || antPathMatcher.match("/api/v1/baselines/active/*", path)
                    // 探针自升级：拉取待办任务与下载升级包
                    || antPathMatcher.match("/api/v1/upgrades/tasks/pending/*", path)
                    || antPathMatcher.match("/api/v1/upgrades/packages/*/download", path);
        }
        if ("PUT".equals(m)) {
            return antPathMatcher.match("/api/v1/policies/commands/*/status", path);
        }
        return false;
    }

    /**
     * 对路径中携带 agentId 的接口做归属校验，防止 Agent 用自身令牌操作其他 Agent 的数据。
     */
    private boolean agentIdMatchesPath(String path, String agentId) {
        if (antPathMatcher.match("/api/v1/policies/commands/pending/*", path)) {
            return agentId.equals(path.substring(path.lastIndexOf('/') + 1));
        }
        // /api/v1/policies/effective/{agentId}
        if (antPathMatcher.match("/api/v1/policies/effective/*", path)) {
            return agentId.equals(path.substring(path.lastIndexOf('/') + 1));
        }
        if (antPathMatcher.match("/api/v1/assets/*/asset-user", path)) {
            String[] segments = path.split("/");
            return segments.length >= 6 && agentId.equals(segments[4]);
        }
        // /api/v1/baselines/active/{agentId}
        if (antPathMatcher.match("/api/v1/baselines/active/*", path)) {
            return agentId.equals(path.substring(path.lastIndexOf('/') + 1));
        }
        // /api/v1/upgrades/tasks/pending/{agentId}：只能拉自己的升级任务
        if (antPathMatcher.match("/api/v1/upgrades/tasks/pending/*", path)) {
            return agentId.equals(path.substring(path.lastIndexOf('/') + 1));
        }
        // /api/v1/baselines/snapshot/{agentId}/{type}
        // split("/") 结果形如 ["", "api", "v1", "baselines", "snapshot", agentId, type]，
        // agentId 落在下标 5，取 4 会拿到字面量 "snapshot" 而永远不匹配
        if (antPathMatcher.match("/api/v1/baselines/snapshot/*/*", path)) {
            String[] segments = path.split("/");
            return segments.length >= 7 && agentId.equals(segments[5]);
        }
        return true;
    }

    private void setIfPresent(HttpHeaders headers, String name, String value) {
        if (value != null && !value.isBlank()) {
            headers.set(name, value);
        }
    }

    /**
     * 把可能含非 ASCII 的值转成可安全写入请求头的形式。
     *
     * <p>纯 ASCII 原样返回，其余做 UTF-8 百分号编码。解码在下游
     * {@code com.xdr.common.datascope.DataScopeHeaders.decode}。
     * 两个实现必须保持一致，改动时同步修改——这是唯一一处刻意的重复，
     * 原因见调用处的注释（网关不能依赖 common）。
     */
    private static String headSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        boolean plain = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c > 0x7E || c == '%') {
                plain = false;
                break;
            }
        }
        return plain ? raw
                : URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        return exchange.getResponse().setComplete();
    }

    private Mono<Void> forbidden(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
    }

    @Override
    public int getOrder() {
        return -1;
    }
}
