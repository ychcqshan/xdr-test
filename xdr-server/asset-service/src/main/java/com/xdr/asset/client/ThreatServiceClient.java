package com.xdr.asset.client;

import com.xdr.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class ThreatServiceClient {

    private final RestTemplate restTemplate;

    @Value("${xdr.services.threat-url:http://localhost:8004}")
    private String threatServiceUrl;

    /**
     * 取某终端当前未处理告警。
     *
     * <h3>为什么不能直接按 List 反序列化</h3>
     * `/api/v1/alerts` 是**分页**接口，返回 `data: {records:[...], total:N, ...}`，
     * 不是 `data: [...]`。原先这里声明成 {@code ApiResponse<List<Map>>}，
     * 于是每次调用都在 Jackson 里抛
     * {@code MismatchedInputException: Cannot deserialize ArrayList from Object value}，
     * 又被外层 catch 吞成一条 error 日志 + 返回空列表。
     *
     * 后果不报错但业务是坏的：健康分里的告警扣分从未生效（恒为 100 分），
     * 详情页的「活跃告警」恒为 0。线上从 2026-12-13 起累计刷了 459 条这类日志，
     * 因为只是 ERROR 日志、页面照常显示，所以一直没被发现。
     *
     * 修法：按分页结构声明，再从 records 里取。顺带把 pageSize 显式放大，
     * 默认分页只回 10 条，扣分会被低估。
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> getActiveAlerts(String agentId) {
        String url = String.format("%s/api/v1/alerts?agentId=%s&status=NEW&page=1&size=200",
                threatServiceUrl, agentId);
        try {
            ResponseEntity<ApiResponse<Map<String, Object>>> response = restTemplate.exchange(
                    url,
                    HttpMethod.GET,
                    null,
                    new ParameterizedTypeReference<ApiResponse<Map<String, Object>>>() {
                    });

            ApiResponse<Map<String, Object>> body = response.getBody();
            if (body == null || body.getCode() != 200 || body.getData() == null) {
                return List.of();
            }
            Object records = body.getData().get("records");
            if (records instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>(list.size());
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        out.add((Map<String, Object>) m);
                    }
                }
                return out;
            }
            // 兼容：若上游将来直接回数组，也不会再抛异常
            log.debug("告警列表返回结构与预期分页不同，agent={}，按空处理", agentId);
        } catch (Exception e) {
            log.error("Failed to fetch alerts for scoring: {}", agentId, e);
        }
        return List.of();
    }
}
