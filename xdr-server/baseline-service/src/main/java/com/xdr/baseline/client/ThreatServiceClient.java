package com.xdr.baseline.client;

import com.xdr.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把基线比对结果转发给威胁服务生成告警。
 * <p>
 * 直连 threat-service（不经网关），因此不需要 Agent/用户令牌；
 * 事件体里的 agentId 由 baseline-service 依据已认证的 Agent 身份填写。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ThreatServiceClient {

    private final RestTemplate restTemplate;

    @Value("${xdr.services.threat-url:http://localhost:8004}")
    private String threatServiceUrl;

    public void reportBaselineDiff(String agentId,
                                   String type,
                                   List<Map<String, Object>> added,
                                   List<Map<String, Object>> removed,
                                   List<Map<String, Object>> modified,
                                   int totalDiff) {
        Map<String, Object> eventData = new HashMap<>();
        eventData.put("type", type);
        eventData.put("totalDiff", totalDiff);
        eventData.put("added", added);
        eventData.put("removed", removed);
        eventData.put("modified", modified);
        eventData.put("source", "baseline-service");

        Map<String, Object> body = new HashMap<>();
        body.put("agentId", agentId);
        body.put("eventType", "BASELINE_DIFF");
        body.put("priority", totalDiff > 10 ? "HIGH" : "MEDIUM");
        body.put("eventData", eventData);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        try {
            ApiResponse<?> resp = restTemplate.postForObject(
                    threatServiceUrl + "/api/v1/events", new HttpEntity<>(body, headers), ApiResponse.class);
            log.info("基线偏差已提交威胁服务: agent={} type={} totalDiff={} resp={}",
                    agentId, type, totalDiff, resp == null ? "null" : resp.getCode());
        } catch (Exception e) {
            // 告警失败不影响比对结果的落库
            log.error("提交基线告警失败: agent={} type={}", agentId, type, e);
        }
    }
}
