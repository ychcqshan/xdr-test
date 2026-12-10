package com.xdr.insight.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.common.exception.UnauthorizedException;
import com.xdr.insight.core.AgentRole;
import com.xdr.insight.core.Catalog;
import com.xdr.insight.dto.AskRequest;
import com.xdr.insight.dto.SessionCreateRequest;
import com.xdr.insight.dto.SessionUpdateRequest;
import com.xdr.insight.model.ChatSession;
import com.xdr.insight.service.ChatSessionService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能分析接口（insight-service 8008）。
 * 用户身份一律取自网关透传的 X-User-Id：直连本服务不带该头会直接 401，
 * 这样"绕过网关改 userId 读别人会话"这条路径不存在。
 */
@RestController
@RequestMapping("/api/v1/insight")
@RequiredArgsConstructor
public class InsightController {

    private final ChatSessionService chatService;

    // ==================== 会话 ====================

    @PostMapping("/chat/sessions")
    public ApiResponse<ChatSession> createSession(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @RequestBody(required = false) SessionCreateRequest req) {
        return ApiResponse.ok(chatService.create(requireUser(userId),
                req == null ? new SessionCreateRequest() : req));
    }

    @GetMapping("/chat/sessions")
    public ApiResponse<Object> listSessions(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String role,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "30") int size) {
        return ApiResponse.ok(chatService.list(requireUser(userId), keyword, role, page, size));
    }

    @GetMapping("/chat/sessions/{id}")
    public ApiResponse<Object> sessionDetail(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id) {
        return ApiResponse.ok(chatService.detail(requireUser(userId), id));
    }

    @PatchMapping("/chat/sessions/{id}")
    public ApiResponse<ChatSession> updateSession(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id,
            @RequestBody SessionUpdateRequest req) {
        return ApiResponse.ok(chatService.update(requireUser(userId), id, req));
    }

    @DeleteMapping("/chat/sessions/{id}")
    public ApiResponse<Void> deleteSession(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id) {
        chatService.delete(requireUser(userId), id);
        return ApiResponse.ok();
    }

    // ==================== 消息 ====================

    /** 同步返回完整回答；SSE 流式在 S2 接入，前端调用方式不变（只多一个流式开关） */
    @PostMapping("/chat/sessions/{id}/messages")
    public ApiResponse<Object> ask(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id,
            @RequestBody AskRequest req) {
        return ApiResponse.ok(chatService.ask(requireUser(userId), id, req));
    }

    @GetMapping("/chat/sessions/{id}/messages")
    public ApiResponse<Object> messages(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id) {
        return ApiResponse.ok(chatService.messages(requireUser(userId), id));
    }

    // ==================== 角色与 Skill ====================

    @GetMapping("/agents")
    public ApiResponse<List<Map<String, Object>>> agents(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        requireUser(userId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentRole r : Catalog.roles()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("name", r.getName());
            m.put("tagline", r.getTagline());
            m.put("scope", r.getScope());
            m.put("forbidden", r.getForbidden());
            m.put("skills", r.getSkills());
            m.put("suggestions", r.getSuggestions());
            out.add(m);
        }
        return ApiResponse.ok(out);
    }

    @GetMapping("/skills")
    public ApiResponse<List<Map<String, Object>>> skills(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        return ApiResponse.ok(chatService.skills(requireUser(userId)));
    }

    @PostMapping("/skills/{id}/toggle")
    public ApiResponse<Void> toggleSkill(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id,
            @RequestBody Map<String, Object> body) {
        boolean enabled = body.get("enabled") == null || Boolean.TRUE.equals(body.get("enabled"))
                || "true".equals(String.valueOf(body.get("enabled")));
        chatService.toggleSkill(requireUser(userId), id, enabled);
        return ApiResponse.ok();
    }

    private String requireUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new UnauthorizedException("未识别当前用户，请通过网关访问");
        }
        return userId;
    }
}
