package com.xdr.common.util;

import io.jsonwebtoken.*;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * JWT工具类
 */
public class JwtUtil {

    public static final String CLAIM_TOKEN_TYPE = "tokenType";
    public static final String TOKEN_TYPE_USER = "USER";
    public static final String TOKEN_TYPE_AGENT = "AGENT";
    public static final String TOKEN_TYPE_REFRESH = "REFRESH";

    private static final long EXPIRATION = 2 * 60 * 60 * 1000L; // 2小时
    private static final long REFRESH_EXPIRATION = 7 * 24 * 60 * 60 * 1000L; // 7天
    public static final long AGENT_EXPIRATION_SECONDS = 30L * 24 * 60 * 60; // 30天
    private static final long AGENT_EXPIRATION = AGENT_EXPIRATION_SECONDS * 1000L;

    private final SecretKey key;

    public JwtUtil(String secret) {
        this.key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret));
    }

    public String generateToken(String subject, Map<String, Object> claims) {
        Map<String, Object> tokenClaims = new HashMap<>(claims);
        tokenClaims.putIfAbsent(CLAIM_TOKEN_TYPE, TOKEN_TYPE_USER);
        return buildToken(subject, tokenClaims, EXPIRATION);
    }

    /**
     * 签发 Agent 专用令牌。Agent 令牌不能访问管理端接口，管理端令牌也不能冒充 Agent。
     */
    public String generateAgentToken(String agentId, Map<String, Object> claims) {
        Map<String, Object> tokenClaims = claims == null ? new HashMap<>() : new HashMap<>(claims);
        tokenClaims.put(CLAIM_TOKEN_TYPE, TOKEN_TYPE_AGENT);
        tokenClaims.put("role", TOKEN_TYPE_AGENT);
        return buildToken(agentId, tokenClaims, AGENT_EXPIRATION);
    }

    public String generateRefreshToken(String subject) {
        Map<String, Object> claims = new HashMap<>();
        claims.put(CLAIM_TOKEN_TYPE, TOKEN_TYPE_REFRESH);
        return buildToken(subject, claims, REFRESH_EXPIRATION);
    }

    private String buildToken(String subject, Map<String, Object> claims, long expirationMillis) {
        return Jwts.builder()
                .subject(subject)
                .claims(claims)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + expirationMillis))
                .signWith(key)
                .compact();
    }

    public Claims parseToken(String token) {
        return Jwts.parser()
                .verifyWith(key)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public String getSubject(String token) {
        return parseToken(token).getSubject();
    }

    /**
     * 校验令牌可用。
     *
     * 注意：过期抛的是 ExpiredJwtException，它是 JwtException 的子类，所以捕获 JwtException
     * 能覆盖；但历史实现只用它判断"是否过期"，没有区分"过期"与"伪造"，
     * 导致 refresh 接口对任何解析失败的令牌都回同一条"RefreshToken已过期"，
     * 前端拿到 401 后无法判断该重新登录还是重试。这里补一个显式的过期判定。
     */
    public boolean isTokenValid(String token) {
        try {
            parseToken(token);
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    /** 令牌是否仅因过期而失效（用于给前端明确提示） */
    public boolean isExpired(String token) {
        try {
            parseToken(token);
            return false;
        } catch (ExpiredJwtException e) {
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 读取 tokenType，找不到返回 null */
    public String getTokenType(String token) {
        try {
            Object t = parseToken(token).get(CLAIM_TOKEN_TYPE);
            return t == null ? null : String.valueOf(t);
        } catch (Exception e) {
            return null;
        }
    }
}
