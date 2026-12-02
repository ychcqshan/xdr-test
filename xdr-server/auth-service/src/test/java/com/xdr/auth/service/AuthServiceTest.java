package com.xdr.auth.service;

import com.xdr.auth.dto.AgentRegisterRequest;
import com.xdr.auth.dto.AgentRegisterResponse;
import com.xdr.auth.mapper.UserInfoMapper;
import com.xdr.common.util.JwtUtil;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    private static final String SECRET =
            "Y3lYZHJQbGF0Zm9ybVNlY3JldEtleUZvckpXVFRva2VuR2VuZXJhdGlvbjIwMjY=";

    @Mock
    private UserInfoMapper userMapper;
    @Mock
    private PasswordEncoder passwordEncoder;

    // StringRedisTemplate 是具体类，在 JDK 25 下 Mockito inline mock 会失败；
    // registerAgent 不依赖 Redis，这里直接使用真实实例。
    private final StringRedisTemplate redisTemplate = new StringRedisTemplate();

    private AuthService authService;

    @BeforeEach
    void setUp() {
        authService = new AuthService(userMapper, passwordEncoder, redisTemplate);
        ReflectionTestUtils.setField(authService, "jwtSecret", SECRET);
    }

    @Test
    void registerAgentShouldKeepProvidedAgentIdAndIssueAgentToken() {
        String agentId = "AGENT-ABCDEF1234567890";
        AgentRegisterRequest request = new AgentRegisterRequest();
        request.setAgentId(agentId);
        request.setHostname("host-1");
        request.setOsType("WINDOWS");

        AgentRegisterResponse response = authService.registerAgent(request);

        assertEquals(agentId, response.getAgentId());
        assertEquals(JwtUtil.TOKEN_TYPE_AGENT, response.getTokenType());
        assertTrue(response.getExpiresIn() > 29L * 24 * 60 * 60);

        Claims claims = new JwtUtil(SECRET).parseToken(response.getToken());
        assertEquals(agentId, claims.getSubject());
        assertEquals(JwtUtil.TOKEN_TYPE_AGENT, claims.get(JwtUtil.CLAIM_TOKEN_TYPE, String.class));
        assertEquals(JwtUtil.TOKEN_TYPE_AGENT, claims.get("role", String.class));
    }

    @Test
    void registerAgentShouldReplaceInvalidAgentId() {
        AgentRegisterRequest request = new AgentRegisterRequest();
        request.setAgentId("not-a-valid-agent-id");

        AgentRegisterResponse response = authService.registerAgent(request);

        assertTrue(response.getAgentId().startsWith("AGENT-"));
        assertTrue(response.getAgentId().length() > "AGENT-".length());
    }
}
