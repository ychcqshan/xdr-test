package com.xdr.policy.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.policy.model.Policy;
import com.xdr.policy.service.PolicyService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/policies")
@RequiredArgsConstructor
public class PolicyController {

    private final PolicyService policyService;

    /**
     * 获取策略列表（管理端用）。
     *
     * <p>参数全部可选：不传即"不限"。前端列表的查询条按列表要素声明条件，
     * 这里是它的落地点——条件在 SQL 里生效，不在前端数组上过滤。
     */
    @GetMapping
    public ApiResponse<List<Policy>> listPolicies(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String targetId,
            @RequestParam(required = false) Integer status) {
        return ApiResponse.ok(policyService.listPolicies(keyword, scope, status, targetId));
    }

    /** 保存/更新策略 */
    @PostMapping
    public ApiResponse<Void> savePolicy(@RequestBody Policy policy) {
        policyService.savePolicy(policy);
        return ApiResponse.ok();
    }

    /** 获取针对特定Agent生效的策略 (Agent或Heartbeat转发调用) */
    @GetMapping("/effective/{agentId}")
    public ApiResponse<Policy> getEffectivePolicy(
            @PathVariable String agentId,
            @RequestParam(required = false) String groupId) {
        return ApiResponse.ok(policyService.getEffectivePolicy(agentId, groupId));
    }

    /** 创建处置指令 (由 ThreatService 调用) */
    @PostMapping("/commands")
    public ApiResponse<Void> createCommand(@RequestBody com.xdr.policy.model.ResponseCommand command) {
        policyService.createCommand(command);
        return ApiResponse.ok();
    }

    /** 获取待处理指令 (由 Agent 调用) */
    @GetMapping("/commands/pending/{agentId}")
    public ApiResponse<List<com.xdr.policy.model.ResponseCommand>> getPendingCommands(@PathVariable String agentId) {
        return ApiResponse.ok(policyService.getPendingCommands(agentId));
    }

    /** 更新指令执行状态 (由 Agent 调用) */
    @PutMapping("/commands/{commandId}/status")
    public ApiResponse<Void> updateCommandStatus(
            @PathVariable String commandId,
            @RequestParam String status,
            @RequestParam(required = false) String error,
            @RequestHeader(value = "X-Agent-Id", required = false) String gatewayAgentId) {
        policyService.updateCommandStatus(commandId, gatewayAgentId, status, error);
        return ApiResponse.ok();
    }
}
