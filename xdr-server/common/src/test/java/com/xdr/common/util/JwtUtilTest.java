package com.xdr.common.util;

import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtUtilTest {

    private static final String SECRET =
            "Y3lYZHJQbGF0Zm9ybVNlY3JldEtleUZvckpXVFRva2VuR2VuZXJhdGlvbjIwMjY=";

    private final JwtUtil jwtUtil = new JwtUtil(SECRET);

    @Test
    void userTokenShouldCarryUserTypeAndRole() {
        String token = jwtUtil.generateToken("alice", Map.of("role", "ADMIN", "userId", "u-1"));
        Claims claims = jwtUtil.parseToken(token);

        assertEquals("alice", claims.getSubject());
        assertEquals(JwtUtil.TOKEN_TYPE_USER, claims.get(JwtUtil.CLAIM_TOKEN_TYPE, String.class));
        assertEquals("ADMIN", claims.get("role", String.class));
        assertEquals("u-1", claims.get("userId", String.class));
    }

    @Test
    void agentTokenShouldBeMarkedAsAgentAndLongLived() {
        String token = jwtUtil.generateAgentToken("AGENT-ABC12345", Map.of("hostname", "host-1"));
        Claims claims = jwtUtil.parseToken(token);

        assertEquals("AGENT-ABC12345", claims.getSubject());
        assertEquals(JwtUtil.TOKEN_TYPE_AGENT, claims.get(JwtUtil.CLAIM_TOKEN_TYPE, String.class));
        assertEquals(JwtUtil.TOKEN_TYPE_AGENT, claims.get("role", String.class));

        long ttlMillis = claims.getExpiration().getTime() - System.currentTimeMillis();
        assertTrue(ttlMillis > 29L * 24 * 60 * 60 * 1000, "Agent token should be valid for about 30 days");
    }

    @Test
    void refreshTokenShouldBeMarkedAsRefresh() {
        String token = jwtUtil.generateRefreshToken("alice");
        Claims claims = jwtUtil.parseToken(token);

        assertEquals("alice", claims.getSubject());
        assertEquals(JwtUtil.TOKEN_TYPE_REFRESH, claims.get(JwtUtil.CLAIM_TOKEN_TYPE, String.class));
    }
}
