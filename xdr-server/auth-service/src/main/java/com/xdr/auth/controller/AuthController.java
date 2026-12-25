package com.xdr.auth.controller;

import com.xdr.auth.dto.AgentRegisterRequest;
import com.xdr.auth.dto.AgentRegisterResponse;
import com.xdr.auth.dto.LoginRequest;
import com.xdr.auth.dto.LoginResponse;
import com.xdr.auth.service.AgentEnrollAuthenticator;
import com.xdr.auth.service.AuthService;
import com.xdr.common.dto.ApiResponse;
import com.xdr.common.datascope.DataScopeHeaders;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.beans.factory.annotation.Value;

import com.xdr.auth.model.UserInfo;
import java.util.Map;
import java.util.List;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final AgentEnrollAuthenticator enrollAuthenticator;

    @Value("${jwt.secret}")
    private String jwtSecret;

    /** S-AUTH-001: 用户登录 */
    @PostMapping("/login")
    public ApiResponse<LoginResponse> login(@RequestBody LoginRequest request) {
        return ApiResponse.ok(authService.login(request));
    }

    /** S-AUTH-002: 用户登出 */
    @PostMapping("/logout")
    public ApiResponse<Void> logout(@RequestHeader("Authorization") String authorization) {
        String token = authorization.replace("Bearer ", "");
        authService.logout(token);
        return ApiResponse.ok();
    }

    /** S-AUTH-003: Token刷新 */
    @PostMapping("/refresh")
    public ApiResponse<LoginResponse> refreshToken(@RequestBody Map<String, String> body) {
        return ApiResponse.ok(authService.refreshToken(body.get("refreshToken")));
    }

    /**
     * S-AUTH-004: Agent注册
     *
     * 这是全网唯一的匿名可写入口（必须免鉴权，因为探针首次运行还没有令牌），
     * 因此必须校验注册凭证：否则任何人提交一个 agentId 就能拿到 30 天合法身份，
     * 进而向事件接口写入伪造数据。
     *
     * 错误信息刻意不区分"未配置"与"密钥错误"的具体原因之外，也不再回显期望值；
     * 仅在服务端完全未配置密钥时给出部署提示，因为这属于运维可自行修复的配置问题，
     * 而不是攻击者需要知道的信息。
     */
    @PostMapping("/agent/register")
    public ApiResponse<AgentRegisterResponse> registerAgent(
            @RequestBody AgentRegisterRequest request,
            @RequestHeader(value = "X-Enroll-Secret", required = false) String enrollSecret) {
        if (!enrollAuthenticator.authenticate(enrollSecret)) {
            if (enrollAuthenticator.isUnconfigured()) {
                // 运维向错误：密钥没配导致全员注册失败，要让部署者一眼看懂怎么修
                throw new com.xdr.common.exception.BusinessException(503,
                        "服务端未配置探针注册密钥（XDR_ENROLL_SECRET），注册已拒绝");
            }
            throw new com.xdr.common.exception.BusinessException(401, "注册凭证无效");
        }
        return ApiResponse.ok(authService.registerAgent(request));
    }

    /** S-AUTH-005: 获取当前用户信息 */
    @GetMapping("/users/me")
    public ApiResponse<UserInfo> me(@RequestHeader("Authorization") String authorization,
                                    @RequestHeader(value = "X-User-Name", required = false) String xUserName) {
        // 优先从网关透传的 Header 获取用户名，如果为空则从 JWT 解析（兼容直连端口调试）
        // 头里的值可能是百分号编码（登录名若含中文），必须先解码，
        // 否则这里拿到的编码串匹配不到任何用户，接口返回 null
        String loginName = com.xdr.common.datascope.DataScopeHeaders.decode(xUserName);
        if (loginName == null || loginName.isEmpty()) {
            String token = authorization.replace("Bearer ", "");
            com.xdr.common.util.JwtUtil jwtUtil = new com.xdr.common.util.JwtUtil(jwtSecret);
            loginName = jwtUtil.getSubject(token);
        }

        String finalLoginName = loginName;
        return ApiResponse.ok(authService.listUsers().stream()
                .filter(u -> u.getLoginName().equals(finalLoginName))
                .findFirst().orElse(null));
    }

    /** S-AUTH-006: 后台用户管理列表 (Admin)，支持按账号/姓名/部门、角色、状态、单位筛选 */
    @GetMapping("/users")
    public ApiResponse<List<UserInfo>> listUsers(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String role,
            @RequestParam(required = false) String unit,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(authService.listUsers(keyword, role, status, unit));
    }

    /** S-AUTH-007: 创建后台管理用户 (Admin) */
    @PostMapping("/users")
    public ApiResponse<Void> createUser(@RequestBody UserInfo user,
                                        @RequestHeader(value = "X-User-Role", required = false) String role) {
        requireAdmin(role);
        authService.createUser(user);
        return ApiResponse.ok();
    }

    /**
     * S-AUTH-008: 启用/禁用账户 (Admin)。
     *
     * <p>path 用 /users/{id}/status 而不是 PUT /users 整体更新：
     * 启停是一个独立的幂等动作，走整体更新会把"前端回传的整行"当成权威数据，
     * 一旦页面上有哪列没渲染，就会把那个字段写成 null。
     */
    @PutMapping("/users/{id}/status")
    public ApiResponse<Void> updateStatus(@PathVariable String id,
                                          @RequestParam Integer status,
                                          @RequestHeader(value = "X-User-Role", required = false) String role) {
        requireAdmin(role);
        authService.updateStatus(id, status);
        return ApiResponse.ok();
    }

    /** S-AUTH-009: 删除后台管理用户 (Admin)，逻辑删除 */
    @DeleteMapping("/users/{id}")
    public ApiResponse<Void> deleteUser(@PathVariable String id,
                                        @RequestHeader(value = "X-User-Role", required = false) String role) {
        requireAdmin(role);
        authService.deleteUser(id);
        return ApiResponse.ok();
    }

    /** S-AUTH-010: 修改用户基本信息 (Admin)，不含登录名与口令 */
    @PutMapping("/users/{id}")
    public ApiResponse<Void> updateUser(@PathVariable String id, @RequestBody UserInfo user,
                                        @RequestHeader(value = "X-User-Role", required = false) String role) {
        requireAdmin(role);
        authService.updateProfile(id, user);
        return ApiResponse.ok();
    }

    /**
     * 网关只做身份透传、不做角色鉴权（全仓只有 insight 的 LLM 配置接口自己判了 ADMIN），
     * 所以用户管理这类高危写接口必须在服务侧自己判。
     *
     * <p>直连端口调试时没有 X-User-Role 头 → 一律拒绝：
     * "取不到角色就放行"等于给出一条绕过路径，而这个接口能删管理员。
     */
    private void requireAdmin(String role) {
        if (role == null || !"ADMIN".equalsIgnoreCase(DataScopeHeaders.decode(role))) {
            throw new com.xdr.common.exception.BusinessException(403, "仅管理员可管理用户账户");
        }
    }
}
