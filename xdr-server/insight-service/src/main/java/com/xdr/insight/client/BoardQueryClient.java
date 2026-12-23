package com.xdr.insight.client;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;

/**
 * 看板取数客户端：只读，只打固定路径。
 *
 * 与 InsightQueryClient 的区别：那个面向"单次问答"（每次只取一个对象，带 QueryResult 语义），
 * 这个面向"整屏看板"（一次取一批列表，由 BoardService 在内存里聚合）。
 * 失败一律返回空集合而非抛异常 —— 看板少一块也要能开，不能整页 500。
 */
@Slf4j
@Component
public class BoardQueryClient {

    private final RestTemplate restTemplate;

    @Value("${xdr.services.asset-url:http://localhost:8002}")
    private String assetUrl;
    @Value("${xdr.services.threat-url:http://localhost:8004}")
    private String threatUrl;
    @Value("${xdr.services.compliance-url:http://localhost:8007}")
    private String complianceUrl;

    /** 资产台账一次最多拉这么多条：超过部分按分页补，避免单次响应过大 */
    private static final int ASSET_PAGE = 500;
    private static final int ASSET_MAX_PAGES = 4;

    public BoardQueryClient(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    public Map<String, Object> assetStats() {
        return getMap(assetUrl + "/api/v1/assets/stats");
    }

    /** 全量资产台账（分页拼起来）。看板的部门排名、版本风险、探针覆盖都靠它 */
    public List<Map<String, Object>> assets() {
        java.util.List<Map<String, Object>> all = new java.util.ArrayList<>();
        for (int page = 1; page <= ASSET_MAX_PAGES; page++) {
            Map<String, Object> data = getMap(assetUrl + "/api/v1/assets?page=" + page + "&size=" + ASSET_PAGE);
            if (data == null) {
                break;
            }
            List<Map<String, Object>> records = castList(data.get("records"));
            all.addAll(records);
            Object totalObj = data.get("total");
            long total = totalObj instanceof Number n ? n.longValue() : all.size();
            if (records.size() < ASSET_PAGE || all.size() >= total) {
                break;
            }
        }
        return all;
    }

    public Map<String, Object> alertStats() {
        return getMap(threatUrl + "/api/v1/alerts/stats");
    }

    /**
     * 告警列表。level / status 为空表示不限。
     * size 上限 200：看板只需要"最近一批"，全量统计走 /alerts/stats。
     */
    public List<Map<String, Object>> alerts(String level, String status, int size) {
        StringBuilder url = new StringBuilder(threatUrl)
                .append("/api/v1/alerts?page=1&size=").append(Math.max(1, Math.min(200, size)));
        if (level != null && !level.isBlank()) {
            url.append("&level=").append(level);
        }
        if (status != null && !status.isBlank()) {
            url.append("&status=").append(status);
        }
        Map<String, Object> data = getMap(url.toString());
        return data == null ? List.of() : castList(data.get("records"));
    }

    public List<Map<String, Object>> complianceResults(String agentId) {
        List<Map<String, Object>> list = getList(complianceUrl + "/api/v1/compliance/results/" + agentId);
        return list == null ? List.of() : list;
    }

    public Map<String, Object> assetSummary(String agentId) {
        return getMap(assetUrl + "/api/v1/assets/" + agentId + "/summary");
    }

    // ---------------- 内部工具 ----------------

    private Map<String, Object> getMap(String url) {
        try {
            ResponseEntity<Map<String, Object>> resp = restTemplate.exchange(java.net.URI.create(url), HttpMethod.GET, null,
                    new ParameterizedTypeReference<>() {
                    });
            Object body = resp.getBody();
            if (body instanceof Map<?, ?> m) {
                if (m.get("code") instanceof Number n && n.intValue() != 200) {
                    log.warn("看板取数返回非 200: {} -> {}", url, m.get("message"));
                    return null;
                }
                Object data = m.get("data");
                return data instanceof Map<?, ?> dm ? castMap(dm) : Map.of();
            }
        } catch (Exception e) {
            log.warn("看板取数失败 {}: {}", url, e.getMessage());
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getList(String url) {
        try {
            ResponseEntity<Map<String, Object>> resp = restTemplate.exchange(java.net.URI.create(url), HttpMethod.GET, null,
                    new ParameterizedTypeReference<>() {
                    });
            Object body = resp.getBody();
            if (body instanceof Map<?, ?> m) {
                Object data = m.get("data");
                if (data instanceof List<?> l) {
                    return (List<Map<String, Object>>) l;
                }
                return List.of();
            }
        } catch (Exception e) {
            log.warn("看板取数失败 {}: {}", url, e.getMessage());
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        return o instanceof List ? (List<Map<String, Object>>) o : List.of();
    }
}
