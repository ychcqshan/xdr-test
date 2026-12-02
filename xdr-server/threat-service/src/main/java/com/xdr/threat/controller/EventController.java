package com.xdr.threat.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.threat.model.Event;
import com.xdr.threat.service.AlertService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/events")
@RequiredArgsConstructor
public class EventController {

    private final AlertService alertService;

    /** S-THR-001: Agent事件上报入口 */
    @PostMapping
    public ApiResponse<Event> receiveEvent(
            @RequestBody Map<String, Object> eventData,
            @RequestHeader(value = "X-Agent-Id", required = false) String gatewayAgentId) {
        // 网关注入的身份优先，事件体里的 agentId 只作为直连调试时的回退
        if (gatewayAgentId != null && !gatewayAgentId.isBlank()) {
            eventData.put("agentId", gatewayAgentId);
        }
        return ApiResponse.ok(alertService.receiveEvent(eventData));
    }
}
