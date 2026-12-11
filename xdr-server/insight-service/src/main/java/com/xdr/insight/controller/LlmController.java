package com.xdr.insight.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.common.exception.BusinessException;
import com.xdr.common.exception.UnauthorizedException;
import com.xdr.insight.dto.LlmConfigRequest;
import com.xdr.insight.service.LlmConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 大模型配置接口。
 * <p>
 * 读：所有登录用户可看状态（问答页要靠它决定徽标显示「规则模式」还是「模型增强」）。
 * 写/测：仅管理员。这里没有引入 RBAC 框架，直接用网关透传的 X-User-Role 做最小校验 ——
 * 直连 8008 拿不到该头，等于写不了，比"前端隐藏按钮"可靠。
 */
@RestController
@RequestMapping("/api/v1/insight/llm")
@RequiredArgsConstructor
public class LlmController {

    private final LlmConfigService configService;

    @GetMapping("/config")
    public ApiResponse<Map<String, Object>> config(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        requireUser(userId);
        return ApiResponse.ok(configService.view());
    }

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        requireUser(userId);
        return ApiResponse.ok(configService.status());
    }

    @PutMapping("/config")
    public ApiResponse<Map<String, Object>> save(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestHeader(value = "X-User-Name", required = false) String name,
            @RequestBody LlmConfigRequest req) {
        requireUser(userId);
        requireAdmin(role);
        return ApiResponse.ok(configService.save(req, name == null ? userId : name));
    }

    /** 连通测试：可以直接测还没保存的表单，也可以测已存配置 */
    @PostMapping("/test")
    public ApiResponse<Map<String, Object>> test(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @RequestHeader(value = "X-User-Role", required = false) String role,
            @RequestBody(required = false) LlmConfigRequest req) {
        requireUser(userId);
        requireAdmin(role);
        return ApiResponse.ok(configService.test(req));
    }

    private String requireUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new UnauthorizedException("未识别当前用户，请通过网关访问");
        }
        return userId;
    }

    private void requireAdmin(String role) {
        if (role == null || !"ADMIN".equalsIgnoreCase(role.trim())) {
            throw new BusinessException(403, "仅管理员可修改大模型配置");
        }
    }
}
