package com.xdr.insight.client;

import com.xdr.common.dto.ApiResponse;
import com.xdr.insight.core.QueryResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预置查询客户端：只允许打这几条固定路径。
 * 所有查询都是只读 GET，且不接受任何来自提问文本的拼接参数（agentId 只从会话绑定里取）。
 * 调用失败一律转成 failed 状态而非抛异常——回答要能照常生成，只是把"没取到"写进依据。
 */
@Slf4j
@Component
public class InsightQueryClient {

    private final RestTemplate restTemplate;

    @Value("${xdr.services.asset-url:http://localhost:8002}")
    private String assetUrl;
    @Value("${xdr.services.baseline-url:http://localhost:8003}")
    private String baselineUrl;
    @Value("${xdr.services.threat-url:http://localhost:8004}")
    private String threatUrl;
    @Value("${xdr.services.policy-url:http://localhost:8005}")
    private String policyUrl;
    @Value("${xdr.services.compliance-url:http://localhost:8007}")
    private String complianceUrl;

    public InsightQueryClient(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    /** q.asset.stats */
    public QueryResult assetStats() {        long t0 = System.currentTimeMillis();
        Map<String, Object> data = getMap(assetUrl + "/api/v1/assets/stats");
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.asset.stats", "asset-service", cost, "资产统计未取到（服务无响应或超时）");
        }
        long total = num(data.get("total"));
        long online = num(data.get("online"));
        String summary = String.format("终端总数 %d 台，在线 %d 台，离线 %d 台", total, online, Math.max(0, total - online));
        return QueryResult.ok("q.asset.stats", "asset-service", (int) total, cost, summary, data);
    }

    /**
     * q.asset.detail
     * 走轻量摘要接口而不是 /details：后者要把每一条进程/端口/软件 JSON 逐个反序列化，
     * 再加三次事件查询与两次跨服务调用，实测 ~4s，会拖垮整条回答链路。
     * 问答只需要"属性 + 各类计数"，明细留给资产详情页。
     */
    public QueryResult assetDetail(String agentId) {
        long t0 = System.currentTimeMillis();
        if (agentId == null || agentId.isBlank()) {
            return QueryResult.failed("q.asset.detail", "asset-service", 0, "未绑定终端，无法取单机详情");
        }
        Map<String, Object> data = getMap(assetUrl + "/api/v1/assets/" + agentId + "/summary");
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.asset.detail", "asset-service", cost,
                    "终端摘要未取到（该终端可能不在资产库，或服务超时）");
        }
        Map<String, Object> counts = data.get("counts") instanceof Map<?, ?> cm ? castMap(cm) : Map.of();
        int processes = (int) num(counts.get("PROCESS"));
        int ports = (int) num(counts.get("NETWORK"));
        int softwares = (int) num(counts.get("SOFTWARE"));
        String hostname = str(data.get("hostname"));
        String os = (str(data.get("osType")) + " " + str(data.get("osVersion"))).trim();
        String summary = String.format("%s（%s）：进程 %d、端口 %d、软件 %d，状态 %s",
                hostname.isBlank() ? agentId : hostname, os.isBlank() ? "未知系统" : os,
                processes, ports, softwares, str(data.get("status")));
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("info", data);
        pack.put("counts", counts);
        pack.put("agentId", agentId);
        return QueryResult.ok("q.asset.detail", "asset-service",
                processes + ports + softwares, cost, summary, pack);
    }

    /** q.alert.stats */
    public QueryResult alertStats() {
        long t0 = System.currentTimeMillis();
        Map<String, Object> data = getMap(threatUrl + "/api/v1/alerts/stats");
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.alert.stats", "threat-service", cost, "告警统计未取到（服务无响应或超时）");
        }
        long total = num(data.get("total"));
        long fresh = num(data.get("new"));
        String summary = String.format("告警累计 %d 条，待处置 %d 条", total, fresh);
        return QueryResult.ok("q.alert.stats", "threat-service", (int) total, cost, summary, data);
    }

    /**
     * q.alert.recent
     * agentId 必须能传：不按终端过滤的话，"这台机器有 8 条高危"其实是全网的高危，
     * 结论会被算到不相干的机器头上，这是最容易被当真的错。
     */
    public QueryResult recentAlerts(String agentId, String level, int size) {
        long t0 = System.currentTimeMillis();
        StringBuilder url = new StringBuilder(threatUrl)
                .append("/api/v1/alerts?page=1&size=").append(size);
        if (level != null && !level.isBlank()) {
            url.append("&level=").append(level);
        }
        if (agentId != null && !agentId.isBlank()) {
            url.append("&agentId=").append(agentId);
        }
        Map<String, Object> data = getMap(url.toString());
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.alert.recent", "threat-service", cost, "近期告警未取到（服务无响应或超时）");
        }
        List<Map<String, Object>> records = castList(data.get("records"));
        String scope = agentId == null || agentId.isBlank() ? "全网" : "该终端";
        String summary = records.isEmpty()
                ? scope + "按当前筛选条件没有告警记录"
                : String.format("%s取到 %d 条告警明细", scope, records.size());
        return QueryResult.ok("q.alert.recent", "threat-service", records.size(), cost, summary, records);
    }

    /** q.baseline.stats */
    public QueryResult baselineStats(String agentId) {
        long t0 = System.currentTimeMillis();
        if (agentId == null || agentId.isBlank()) {
            return QueryResult.failed("q.baseline.stats", "baseline-service", 0, "未绑定终端，无法取基线偏差");
        }
        Map<String, Object> data = getMap(baselineUrl + "/api/v1/baselines/stats/" + agentId);
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.baseline.stats", "baseline-service", cost, "基线统计未取到（服务无响应或超时）");
        }
        long totalDiff = num(data.get("totalDiff"));
        String version = str(data.get("version"));
        String summary = version.isBlank()
                ? String.format("当前偏差 %d 条，基线版本未标注", totalDiff)
                : String.format("当前偏差 %d 条，基线版本 %s", totalDiff, version);
        return QueryResult.ok("q.baseline.stats", "baseline-service", (int) totalDiff, cost, summary, data);
    }

    /** q.compliance.result */
    public QueryResult complianceResult(String agentId) {
        long t0 = System.currentTimeMillis();
        if (agentId == null || agentId.isBlank()) {
            return QueryResult.failed("q.compliance.result", "compliance-service", 0, "未绑定终端，无法取合规结果");
        }
        List<Map<String, Object>> data = getList(complianceUrl + "/api/v1/compliance/results/" + agentId);
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.compliance.result", "compliance-service", cost, "合规结果未取到（服务无响应或超时）");
        }
        int fails = 0;
        int pass = 0;
        for (Map<String, Object> r : data) {
            String st = str(r.get("status"));
            if ("FAIL".equalsIgnoreCase(st)) {
                fails++;
            } else if ("PASS".equalsIgnoreCase(st)) {
                pass++;
            }
        }
        String summary;
        if (data.isEmpty()) {
            summary = "该终端尚无合规检查结果（可能未下发检查或探针未上报）";
        } else if (fails == 0 && pass == 0) {
            summary = String.format("合规记录 %d 份，但状态既非 PASS 也非 FAIL（可能仍在检查中，需回看明细）", data.size());
        } else {
            summary = String.format("合规记录 %d 份，达标 %d 份、不达标 %d 份", data.size(), pass, fails);
        }
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("results", data);
        pack.put("failedStandards", fails);
        pack.put("passedStandards", pass);
        return QueryResult.ok("q.compliance.result", "compliance-service", data.size(), cost, summary, pack);
    }

    /** q.policy.effective */
    public QueryResult effectivePolicy(String agentId) {
        long t0 = System.currentTimeMillis();
        if (agentId == null || agentId.isBlank()) {
            return QueryResult.failed("q.policy.effective", "policy-service", 0, "未绑定终端，无法取生效策略");
        }
        Map<String, Object> data = getMap(policyUrl + "/api/v1/policies/effective/" + agentId);
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("q.policy.effective", "policy-service", cost,
                    "生效策略未取到（服务无响应，或该终端未命中任何策略）");
        }
        String name = str(data.get("name"));
        String version = str(data.get("version"));
        int contentLen = str(data.get("content")).length();
        String summary = String.format("生效策略「%s」版本 %s，配置体 %d 字符", name, version, contentLen);
        return QueryResult.ok("q.policy.effective", "policy-service", 1, cost, summary, data);
    }

    /**
     * 关联对象下拉用的终端候选列表。
     * 只回 agentId / 主机名 / IP / 系统 / 在线状态 —— 绑定时用户认的是主机名，
     * 让他在资产页复制 32 位 agentId 是最容易被放弃的一步。
     */
    public List<Map<String, Object>> assetOptions(String keyword, int size) {
        StringBuilder url = new StringBuilder(assetUrl)
                .append("/api/v1/assets?page=1&size=").append(Math.max(1, Math.min(50, size)));
        if (keyword != null && !keyword.isBlank()) {
            url.append("&keyword=").append(java.net.URLEncoder.encode(keyword.trim(),
                    java.nio.charset.StandardCharsets.UTF_8));
        }
        Map<String, Object> data = getMap(url.toString());
        if (data == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, Object> r : castList(data.get("records"))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", r.get("agentId"));
            m.put("hostname", r.get("hostname"));
            m.put("ipAddress", r.get("ipAddress"));
            m.put("osType", r.get("osType"));
            m.put("osVersion", r.get("osVersion"));
            m.put("status", r.get("status"));
            m.put("agentVersion", r.get("agentVersion"));
            m.put("department", r.get("department"));
            m.put("responsiblePerson", r.get("responsiblePerson"));
            out.add(m);
        }
        return out;
    }

    // ---------------- 内部工具 ----------------
    /** REST 返回统一是 {code,message,data}，这里只取内层 data */
    @SuppressWarnings("unchecked")
    private Map<String, Object> getMap(String url) {
        try {
            ResponseEntity<Map<String, Object>> resp = restTemplate.exchange(url, HttpMethod.GET, null,
                    new ParameterizedTypeReference<>() {
                    });
            Object body = resp.getBody();
            if (body instanceof Map<?, ?> m) {
                Object data = m.get("data");
                if (m.get("code") instanceof Number n && n.intValue() != 200) {
                    log.warn("查询返回非 200: {} -> {}", url, m.get("message"));
                    return null;
                }
                return data instanceof Map<?, ?> dm ? castMap(dm) : Map.of();
            }
        } catch (Exception e) {
            log.warn("预置查询失败 {}: {}", url, e.getMessage());
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getList(String url) {
        try {
            ResponseEntity<Map<String, Object>> resp = restTemplate.exchange(url, HttpMethod.GET, null,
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
            log.warn("预置查询失败 {}: {}", url, e.getMessage());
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

    private static long num(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return o == null ? 0 : Long.parseLong(o.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int countOf(Object o) {
        if (o instanceof List<?> l) {
            return l.size();
        }
        return 0;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
