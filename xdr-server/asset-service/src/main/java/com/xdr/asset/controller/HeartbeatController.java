package com.xdr.asset.controller;

import com.xdr.asset.service.AssetService;
import com.xdr.common.dto.ApiResponse;
import com.xdr.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/heartbeat")
@RequiredArgsConstructor
public class HeartbeatController {

    private final AssetService assetService;

    /**
     * A-COMM-004: Agent心跳上报
     * 心跳数据同时用于 S-ASSET-001 资产自动注册/更新 和 S-ASSET-006 在线状态管理
     */
    @PostMapping
    public ApiResponse<Map<String, String>> heartbeat(
            @RequestBody Map<String, Object> data,
            @RequestHeader(value = "X-Agent-Id", required = false) String gatewayAgentId) {
        // 网关注入的身份优先，防止 Agent 伪造其他 agentId 上报
        String agentId = (gatewayAgentId != null && !gatewayAgentId.isBlank())
                ? gatewayAgentId
                : (String) data.get("agentId");
        if (agentId == null || agentId.isBlank()) {
            throw new BusinessException("缺少 agentId");
        }
        data.put("agentId", agentId);
        var asset = assetService.registerOrUpdate(agentId, data);
        return ApiResponse.ok(Map.of("agentId", asset.getAgentId(), "status", "OK"));
    }
}
