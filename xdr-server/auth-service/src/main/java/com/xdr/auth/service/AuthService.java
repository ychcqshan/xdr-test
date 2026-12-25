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
     * 带条件的用户列表。
     *
     * <h3>为什么把条件搬到这里而不是继续在前端 filter</h3>
     * 前端 filter 只能筛已加载的那一批：一旦用户超过一屏（或将来分页），
     * 筛出来的条数与「共 N 条」就对不上，而且用户看不到被筛掉的记录。
     * 条件落在 SQL 上，筛选与总数才是同一套口径。
     *
     * <p>keyword 同时打 loginName / realName / department：这个页面运维找人的
     * 三种入口（账号、姓名、部门）本来就不可预知。
     *
     * <p>返回前清空 password：列表接口原来就把整行（含 BCrypt 哈希）吐给前端，
     * 这在任何角色下都不该发生。
     */
    public java.util.List<UserInfo> listUsers(String keyword, String role, Integer status,
            String unit) {
        LambdaQueryWrapper<UserInfo> query = new LambdaQueryWrapper<>();
        if (org.springframework.util.StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            // 嵌套 and 包住 or：OR 与顶层条件平级会旁路 role / status
            query.and(w -> w.like(UserInfo::getLoginName, kw)
                    .or().like(UserInfo::getRealName, kw)
                    .or().like(UserInfo::getDepartment, kw));
        }
        if (org.springframework.util.StringUtils.hasText(role)) {
            query.eq(UserInfo::getRole, role.trim());
        }
        if (status != null) {
            query.eq(UserInfo::getStatus, status);
        }
        // 跨级单位模糊：账户的单位可能登记在任意一级，运维不该先搞清它落在第几级
        if (org.springframework.util.StringUtils.hasText(unit)) {
            String u = unit.trim();
            query.and(w -> w.like(UserInfo::getUnitLevel1, u)
                    .or().like(UserInfo::getUnitLevel2, u)
                    .or().like(UserInfo::getUnitLevel3, u)
                    .or().like(UserInfo::getUnitLevel4, u)
                    .or().like(UserInfo::getDepartment, u));
        }
        query.orderByDesc(UserInfo::getCreatedAt);
        java.util.List<UserInfo> list = userMapper.selectList(query);
        // 口令哈希不出服务边界：列表页只需要账号信息
        list.forEach(u -> u.setPassword(null));
        return list;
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
     * 启用/禁用账户 - S-AUTH-008 (Admin Only)。
     *
     * <p>禁用后该账号的登录会被 status=1 条件挡掉，下次登录即失败；
     * 已签发的令牌不会立刻失效（无状态 JWT 的固有代价）。
     * 要立即踢下线需要把令牌进黑名单——目前登出接口就是那个机制，
     * 但枚举某用户的所有活跃令牌成本很高，这里不做，改为在页面上明确告诉运维
     * "禁用后新登录立即失效，已登录会话在令牌过期前（最长 2 小时）仍可操作"。
     */
    public void updateStatus(String id, Integer status) {
        if (status == null || (status != 0 && status != 1)) {
            throw new com.xdr.common.exception.BusinessException(400, "状态只能是 0（禁用）或 1（启用）");
        }
        UserInfo user = userMapper.selectById(id);
        if (user == null) {
            throw new com.xdr.common.exception.BusinessException(404, "用户不存在");
        }
        // 不允许把自己锁死：运维误点自己那条禁用会让整个系统再也登不进去
        if (status == 0 && "admin".equalsIgnoreCase(user.getLoginName())) {
            throw new com.xdr.common.exception.BusinessException(400, "内置管理员账号不允许禁用");
        }
        UserInfo patch = new UserInfo();
        patch.setId(id);
        patch.setStatus(status);
        userMapper.updateById(patch);
    }

    /**
     * 删除后台用户 - S-AUTH-009 (Admin Only)。
     *
     * <p>走 MyBatis-Plus 逻辑删除（user_info 继承 BaseEntity 的 @TableLogic deleted），
     * 而不是物理 DELETE：用户可能已在告警/检测记录里作为 handled_by 出现，
     * 物理删除会让历史记录里的处置人变成一个查不到的名字。
     * 逻辑删除后登录查询自动带 deleted=0，所以该账号再也登不进来。
     */
    public void deleteUser(String id) {
        UserInfo user = userMapper.selectById(id);
        if (user == null) {
            throw new com.xdr.common.exception.BusinessException(404, "用户不存在");
        }
        if ("admin".equalsIgnoreCase(user.getLoginName())) {
            throw new com.xdr.common.exception.BusinessException(400, "内置管理员账号不允许删除");
        }
        userMapper.deleteById(id);
    }

    /**
     * 更新用户基本信息（不含口令）- S-AUTH-010 (Admin Only)。
     *
     * <p>只接受姓名/角色/单位/部门/岗位/联系方式，**不接受 loginName 与 password**：
     * 改登录名会让历史记录里的操作人对不上；改口令必须走单独的改密流程
     * （需要校验旧口令或重置确认），不能由一个"编辑资料"接口顺带完成。
     */
    public void updateProfile(String id, UserInfo patch) {
        UserInfo user = userMapper.selectById(id);
        if (user == null) {
            throw new com.xdr.common.exception.BusinessException(404, "用户不存在");
        }
        UserInfo upd = new UserInfo();
        upd.setId(id);
        upd.setRealName(patch.getRealName());
        upd.setRole(patch.getRole());
        upd.setUnitLevel1(patch.getUnitLevel1());
        upd.setUnitLevel2(patch.getUnitLevel2());
        upd.setUnitLevel3(patch.getUnitLevel3());
        upd.setUnitLevel4(patch.getUnitLevel4());
        upd.setDepartment(patch.getDepartment());
        upd.setPost(patch.getPost());
        upd.setPhone(patch.getPhone());
        upd.setEmail(patch.getEmail());
        // updateById 会跳过 null 字段，"清空某个单位"必须写空串而不是 null
        userMapper.updateById(upd);
    }

    /**
     * 验证Token是否在黑名单中
     */
    public boolean isTokenBlacklisted(String token) {
        return Boolean.TRUE.equals(redisTemplate.hasKey("token:blacklist:" + token));
    }
}
