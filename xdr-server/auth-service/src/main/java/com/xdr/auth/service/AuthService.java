package com.xdr.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xdr.auth.dto.AgentRegisterRequest;
import com.xdr.auth.dto.AgentRegisterResponse;
import com.xdr.auth.dto.LoginRequest;
import com.xdr.auth.dto.LoginResponse;
import com.xdr.auth.mapper.UserInfoMapper;
import com.xdr.auth.model.UserInfo;
import com.xdr.common.exception.UnauthorizedException;
import com.xdr.common.util.JwtUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserInfoMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final StringRedisTemplate redisTemplate;

    @Value("${jwt.secret}")
    private String jwtSecret;

    private JwtUtil jwtUtil;

    private JwtUtil getJwtUtil() {
        if (jwtUtil == null) {
            jwtUtil = new JwtUtil(jwtSecret);
        }
        return jwtUtil;
    }

    /**
     * 用户登录 - S-AUTH-001
     */
    public LoginResponse login(LoginRequest request) {
        UserInfo user = userMapper.selectOne(
                new LambdaQueryWrapper<UserInfo>()
                        .eq(UserInfo::getLoginName, request.getUsername())
                        .eq(UserInfo::getStatus, 1));

        if (user == null) {
            throw new UnauthorizedException("用户名或密码错误");
        }

        boolean matches = passwordEncoder.matches(request.getPassword(), user.getPassword());
        if (!matches) {
            throw new UnauthorizedException("用户名或密码错误");
        }

        Map<String, Object> claims = new HashMap<>();
        claims.put("role", user.getRole());
        claims.put("userId", user.getId());
        // 组织归属写进令牌：下游服务只凭网关注入的头就能做数据范围过滤，
        // 不必每层再回查 auth-service（否则每个列表请求都要多一次跨服务调用）
        putOrgClaims(claims, user);

        String accessToken = getJwtUtil().generateToken(user.getLoginName(), claims);
        String refreshToken = getJwtUtil().generateRefreshToken(user.getLoginName());

        return new LoginResponse(
                accessToken,
                refreshToken,
                user.getLoginName(),
                user.getRole(),
                7200 // 2小时
        );
    }

    /**
     * 用户登出 - S-AUTH-002: Token加入Redis黑名单
     */
    public void logout(String token) {
        redisTemplate.opsForValue().set(
                "token:blacklist:" + token, "1", 2, TimeUnit.HOURS);
    }

    /**
     * Token刷新 - S-AUTH-003
     *
     * 必须校验 tokenType=REFRESH。此前只判 isTokenValid，导致：
     *   - 用户拿 accessToken 也能调刷新接口，续出新的 accessToken（令牌越权延长）；
     *   - Agent 令牌（30 天）同样能换成用户令牌。
     * 网关虽然拦了 REFRESH 访问业务接口，但没有拦"业务 token 反向换刷新"。
     */
    public LoginResponse refreshToken(String refreshToken) {
        if (!getJwtUtil().isTokenValid(refreshToken)) {
            throw new UnauthorizedException(getJwtUtil().isExpired(refreshToken)
                    ? "刷新令牌已过期，请重新登录"
                    : "刷新令牌无效，请重新登录");
        }

        String tokenType = getJwtUtil().getTokenType(refreshToken);
        if (!com.xdr.common.util.JwtUtil.TOKEN_TYPE_REFRESH.equals(tokenType)) {
            throw new UnauthorizedException("令牌类型不匹配，请重新登录");
        }

        String username = getJwtUtil().getSubject(refreshToken);
        UserInfo user = userMapper.selectOne(
                new LambdaQueryWrapper<UserInfo>()
                        .eq(UserInfo::getLoginName, username)
                        .eq(UserInfo::getStatus, 1));

        if (user == null) {
            throw new UnauthorizedException("用户不存在或已禁用");
        }

        Map<String, Object> claims = new HashMap<>();
        claims.put("role", user.getRole());
        claims.put("userId", user.getId());
        putOrgClaims(claims, user);

        String newAccessToken = getJwtUtil().generateToken(user.getLoginName(), claims);
        String newRefreshToken = getJwtUtil().generateRefreshToken(user.getLoginName());

        return new LoginResponse(
                newAccessToken,
                newRefreshToken,
                user.getLoginName(),
                user.getRole(),
                7200);
    }

    /**
     * 把组织层级写进令牌。
     *
     * 约定：unit1=一级单位（集团），unit2=二级单位，unit3=三级单位，unit4=四级单位，
     * dept=部门。层级越深可见范围越小——一级看全部，二级看本级及下级，
     * 三级看本级及部门。空值不写入，下游据此判断"该级未设置"。
     */
    private void putOrgClaims(Map<String, Object> claims, UserInfo user) {
        putIfText(claims, "unit1", user.getUnitLevel1());
        putIfText(claims, "unit2", user.getUnitLevel2());
        putIfText(claims, "unit3", user.getUnitLevel3());
        putIfText(claims, "unit4", user.getUnitLevel4());
        putIfText(claims, "dept", user.getDepartment());
    }

    private void putIfText(Map<String, Object> claims, String key, String value) {
        if (value != null && !value.isBlank()) {
            claims.put(key, value);
        }
    }

    /**
     * Agent注册 - S-AUTH-004
     */
    public AgentRegisterResponse registerAgent(AgentRegisterRequest request) {
        String agentId = request.getAgentId();
        if (agentId == null || !agentId.matches("AGENT-[A-Z0-9]{8,32}")) {
            agentId = "AGENT-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16).toUpperCase();
        }

        Map<String, Object> claims = new HashMap<>();
        claims.put("hostname", request.getHostname());
        claims.put("osType", request.getOsType());
        claims.put("cpuArch", request.getCpuArch());
        claims.put("agentVersion", request.getAgentVersion());

        String agentToken = getJwtUtil().generateAgentToken(agentId, claims);
        return new AgentRegisterResponse(
                agentId,
                agentToken,
                JwtUtil.TOKEN_TYPE_AGENT,
                JwtUtil.AGENT_EXPIRATION_SECONDS);
    }

    /**
     * 获取用户信息 - S-AUTH-005
     */
    public UserInfo me(String userId) {
        return userMapper.selectById(userId);
    }

    /**
     * 用户管理列表 - S-AUTH-006 (Admin Only)
     */
    public java.util.List<UserInfo> listUsers() {
        return userMapper.selectList(new LambdaQueryWrapper<UserInfo>().orderByDesc(UserInfo::getCreatedAt));
    }

    /**
     * 创建后台用户 - S-AUTH-007 (Admin Only)
     */
    public void createUser(UserInfo user) {
        user.setPassword(passwordEncoder.encode(user.getPassword()));
        user.setStatus(1);
        userMapper.insert(user);
    }

    /**
     * 验证Token是否在黑名单中
     */
    public boolean isTokenBlacklisted(String token) {
        return Boolean.TRUE.equals(redisTemplate.hasKey("token:blacklist:" + token));
    }
}
