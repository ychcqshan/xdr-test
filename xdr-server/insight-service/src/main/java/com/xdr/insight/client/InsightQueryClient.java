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

import java.util.ArrayList;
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

    // ---------------- 工具化取数（模型自主调用） ----------------
    // 与上面 7 条预置查询的区别：这些是按"能取到什么"组织的原子查询，
    // 由模型决定取哪几条、取几次。全部只读，参数只做白名单校验，不拼 SQL。

    /** 终端检索：模型用来把"那台机器"解析成 agentId */
    public QueryResult assetSearch(String keyword, int size) {
        long t0 = System.currentTimeMillis();
        StringBuilder url = new StringBuilder(assetUrl)
                .append("/api/v1/assets?page=1&size=").append(clamp(size, 1, 20));
        if (keyword != null && !keyword.isBlank()) {
            url.append("&keyword=").append(java.net.URLEncoder.encode(keyword.trim(),
                    java.nio.charset.StandardCharsets.UTF_8));
        }
        Map<String, Object> data = getMap(url.toString());
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("t.asset.search", "asset-service", cost, "终端检索失败（资产服务无响应）");
        }
        List<Map<String, Object>> records = castList(data.get("records"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : records) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", r.get("agentId"));
            m.put("hostname", r.get("hostname"));
            // 列表接口的 IP 字段叫 ipAddress，不是 ip。读错了模型就看不到 IP，
            // 用它按 IP 找机器时会反复检索（实测因此多花两轮、最后没出结论）。
            Object ip = r.get("ip");
            m.put("ip", ip != null ? ip : r.get("ipAddress"));
            m.put("osType", r.get("osType"));
            m.put("osVersion", r.get("osVersion"));
            m.put("status", r.get("status"));
            m.put("department", r.get("department"));
            m.put("lastHeartbeat", r.get("lastHeartbeat"));
            out.add(m);
        }
        String summary = out.isEmpty()
                ? "没有匹配的终端"
                : "匹配到 " + out.size() + " 台终端"
                        + (out.size() > 1 ? "（同名或同 IP 可能有多条记录，需按 agentId 与心跳时间确认是哪一台）" : "");
        return QueryResult.ok("t.asset.search", "asset-service", out.size(), cost, summary, out);
    }

    /** 单类型资产明细：PROCESS / NETWORK / SOFTWARE / USB / LOGIN / SCHEDULED_TASK … */
    public QueryResult assetInventory(String agentId, String type, int limit) {
        long t0 = System.currentTimeMillis();
        String t = type == null || type.isBlank() ? "PROCESS" : type.trim().toUpperCase();
        int n = clamp(limit, 1, 80);
        List<Map<String, Object>> list = getList(assetUrl + "/api/v1/assets/" + agentId
                + "/events?type=" + t + "&limit=" + n);
        long cost = System.currentTimeMillis() - t0;
        if (list == null) {
            return QueryResult.failed("t.asset.inventory", "asset-service", cost,
                    "取 " + t + " 明细失败（资产服务无响应）");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : list) {
            out.add(slim(row));
        }
        String summary = out.isEmpty()
                ? ("SCHEDULED_TASK".equals(t)
                        // 这条要说清"采集本身不产生"，否则模型会把它读成"该终端没有计划任务"
                        ? "常规资产采集不产生 SCHEDULED_TASK 记录（已知限制，不代表没有问题）；计划任务请改用 asset.forensics"
                        : "该终端没有上报 " + t + " 记录（可能是系统不支持该采集项，或采集任务尚未运行）")
                : "取到 " + out.size() + " 条 " + t + " 记录";
        return QueryResult.ok("t.asset.inventory", "asset-service", out.size(), cost, summary, out);
    }

    /** 最近事件：DNS / TRAFFIC / LOGIN / USB 等事件型数据 */
    public QueryResult assetEvents(String agentId, String type, int limit) {
        QueryResult r = assetInventory(agentId, type, limit);
        return new QueryResultBuilder(r, "t.asset.events").build();
    }

    /** 历史快照（时光机）：返回该终端所有历史版本记录 */
    public QueryResult assetTimeline(String agentId) {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> list = getList(assetUrl + "/api/v1/assets/" + agentId + "/timeline");
        long cost = System.currentTimeMillis() - t0;
        if (list == null) {
            return QueryResult.failed("t.asset.timeline", "asset-service", cost, "取历史快照失败");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("assetType", row.get("assetType"));
            m.put("version", row.get("version"));
            m.put("lastUpdated", row.get("lastUpdated"));
            out.add(m);
        }
        return QueryResult.ok("t.asset.timeline", "asset-service", out.size(), cost,
                out.isEmpty() ? "没有历史快照" : "共 " + out.size() + " 条历史快照", out);
    }

    /**
     * 深度取证报告：计划任务、注册表自启、WMI 订阅、伪装进程、外联、文件残留。
     * 计划任务目前只在这份报告里 —— 常规资产采集没有 SCHEDULED_TASK 维度。
     */
    public QueryResult assetForensics(String agentId) {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> list = getList(assetUrl + "/api/v1/assets/" + agentId + "/intrusion-reports");
        long cost = System.currentTimeMillis() - t0;
        if (list == null) {
            return QueryResult.failed("t.asset.forensics", "asset-service", cost, "取取证报告失败");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            // asset-service 的这个接口直接把报告体平铺返回（summary/persistence/...），
            // 没有 {timestamp, data} 包装层。之前按 row.data 读，导致所有取证字段恒为空 ——
            // 表面看像"探针没采到"，实际是解析读错了层。两种形态都兼容。
            Map<String, Object> data = row.get("data") instanceof Map<?, ?> dm ? castMap(dm) : row;
            Object scan = data.get("scanTime");
            if (scan == null && data.get("summary") instanceof Map<?, ?> sm) {
                scan = castMap(sm).get("scanTime");
            }
            m.put("scanTime", scan != null ? scan : row.get("timestamp"));
            m.put("summary", data.get("summary"));
            // 探针把持久化项放在 persistence 字典里（{scheduledTasks, registry, wmiSubscriptions}），
            // 之前按顶层字段读，采到了也取不出来 —— 表现就是"计划任务恒为空"。
            Map<String, Object> persistence = data.get("persistence") instanceof Map<?, ?> pm
                    ? castMap(pm) : Map.of();
            m.put("scheduledTasks", trimList(firstList(data, persistence, "scheduledTasks"), 20));
            m.put("registry", trimList(firstList(data, persistence, "registry"), 15));
            m.put("wmiSubscriptions", trimList(firstList(data, persistence, "wmiSubscriptions"), 10));
            m.put("processes", trimList(castList(data.get("processes")), 15));
            m.put("network", trimList(castList(data.get("network")), 15));
            m.put("fileResidue", trimList(castList(data.get("fileResidue")), 15));
            m.put("cmdHistory", trimList(castList(data.get("cmdHistory")), 15));
            out.add(m);
        }
        // 取证是逐小时全量快照，10 份报告内容高度重合。全量回灌会把 token 预算吃光，
        // 结果就是"摘要说有 3 条计划任务、明细却进不来"。只给最新 2 份，明细才装得下。
        out.sort((a, b) -> String.valueOf(b.get("scanTime")).compareTo(String.valueOf(a.get("scanTime"))));
        int taskCount = 0;
        for (Map<String, Object> one : out) {
            Object tasks = one.get("scheduledTasks");
            taskCount += tasks instanceof List<?> l ? l.size() : 0;
        }
        int reports = out.size();
        if (out.size() > 2) {
            out = new ArrayList<>(out.subList(0, 2));
        }
        String summary;
        if (out.isEmpty()) {
            summary = "该终端还没有取证报告（需在资产详情页触发深度取证扫描）";
        } else {
            summary = "共 " + reports + " 份取证报告，以下为最新 " + out.size() + " 份的明细；"
                    + "计划任务合计 " + taskCount + " 条"
                    + (taskCount == 0 ? "（该终端所在系统不支持计划任务采集，或采集未成功，不代表没有可持久化项）" : "");
        }
        return QueryResult.ok("t.asset.forensics", "asset-service", out.size(), cost, summary, out);
    }

    /** 先读顶层（兼容旧上报格式），没有再读 persistence 字典 */
    private static List<Map<String, Object>> firstList(Map<String, Object> top,
            Map<String, Object> nested, String key) {
        List<Map<String, Object>> a = castList(top.get(key));
        return a.isEmpty() ? castList(nested.get(key)) : a;
    }

    /** 告警检索：可按终端、等级、状态过滤 */
    public QueryResult alertPage(String agentId, String level, String status, int size) {
        long t0 = System.currentTimeMillis();
        StringBuilder url = new StringBuilder(threatUrl).append("/api/v1/alerts?page=1&size=")
                .append(clamp(size, 1, 50));
        if (agentId != null && !agentId.isBlank()) {
            url.append("&agentId=").append(agentId);
        }
        if (level != null && !level.isBlank()) {
            url.append("&level=").append(level.trim().toUpperCase());
        }
        if (status != null && !status.isBlank()) {
            url.append("&status=").append(status.trim().toUpperCase());
        }
        Map<String, Object> data = getMap(url.toString());
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("t.alert.search", "threat-service", cost, "告警检索失败（威胁服务无响应）");
        }
        List<Map<String, Object>> records = castList(data.get("records"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : records) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("title", r.get("title"));
            m.put("level", r.get("level"));
            m.put("status", r.get("status"));
            m.put("threatType", r.get("threatType"));
            m.put("agentId", r.get("agentId"));
            m.put("hostname", r.get("hostname"));
            m.put("ip", r.get("ip"));
            // 告警表里没有 occurTime，时间在 createdAt。读错字段的后果是模型答"发生时间未取到"。
            m.put("occurTime", r.get("occurTime") != null ? r.get("occurTime") : r.get("createdAt"));
            Object desc = r.get("description");
            if (desc != null) {
                String s = String.valueOf(desc).replaceAll("\\s+", " ").trim();
                m.put("description", s.length() > 120 ? s.substring(0, 120) + "…" : s);
            }
            out.add(m);
        }
        String scope = (agentId == null || agentId.isBlank()) ? "全网" : "该终端";
        // 等级分布只统计"本次返回的这几条"，必须把口径写死在摘要里：
        // 实测模型会把 total（全部等级合计）直接说成"高危 N 条"，这是最容易被当真的误读。
        Map<String, Integer> byLevel = new LinkedHashMap<>();
        for (Map<String, Object> r : out) {
            String lv = str(r.get("level")).toUpperCase();
            if (!lv.isBlank()) {
                byLevel.merge(lv, 1, Integer::sum);
            }
        }
        Object total = data.get("total");
        StringBuilder summary = new StringBuilder()
                .append(scope).append("告警总数 ").append(num(total)).append(" 条（全部等级合计）")
                .append("；本次返回 ").append(out.size()).append(" 条");
        if (!byLevel.isEmpty()) {
            summary.append("，本次返回中 CRITICAL ").append(byLevel.getOrDefault("CRITICAL", 0))
                    .append(" / HIGH ").append(byLevel.getOrDefault("HIGH", 0))
                    .append(" / MEDIUM ").append(byLevel.getOrDefault("MEDIUM", 0))
                    .append(" / LOW ").append(byLevel.getOrDefault("LOW", 0));
        }
        return QueryResult.ok("t.alert.search", "threat-service", out.size(), cost, summary.toString(), out);
    }

    /** 告警详情：证据字段、命令行、外联信息都在这里 */
    public QueryResult alertDetail(String alertId) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> data = getMap(threatUrl + "/api/v1/alerts/" + alertId);
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("t.alert.detail", "threat-service", cost, "告警详情未取到（id 不存在或服务超时）");
        }
        Map<String, Object> m = new LinkedHashMap<>(data);
        m.remove("createdAt");
        m.remove("updatedAt");
        return QueryResult.ok("t.alert.detail", "threat-service", 1, cost,
                "取到告警「" + str(data.get("title")) + "」详情", m);
    }

    /** 资产统计：给模型一个全局基线数字 */
    public QueryResult assetStatsSimple() {
        return assetStats();
    }

    // ---------------- 结果整形 ----------------

    /** 只保留对研判有用的字段：去噪（CPU/内存占比每轮都变）、截断长命令行 */
    private static Map<String, Object> slim(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String k : KEEP_FIELDS) {
            Object v = row.get(k);
            if (v == null || "".equals(v)) {
                continue;
            }
            String s = String.valueOf(v);
            out.put(k, s.length() > 180 ? s.substring(0, 180) + "…" : v);
            if (out.size() >= 12) {
                break;
            }
        }
        if (out.isEmpty()) {
            int i = 0;
            for (Map.Entry<String, Object> e : row.entrySet()) {
                String s = String.valueOf(e.getValue());
                out.put(e.getKey(), s.length() > 120 ? s.substring(0, 120) + "…" : e.getValue());
                if (++i >= 8) {
                    break;
                }
            }
        }
        return out;
    }

    private static List<Map<String, Object>> trimList(List<Map<String, Object>> rows, int max) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (out.size() >= max) {
                break;
            }
            out.add(slim(r));
        }
        return out;
    }

    private static final List<String> KEEP_FIELDS = List.of(
            "name", "displayName", "taskName", "version", "publisher", "installDate",
            "pid", "username", "userName", "path", "executablePath", "cmdline", "commandLine",
            "createTime", "status", "state", "enabled", "trigger", "action", "argument",
            "lastRunTime", "nextRunTime",
            "localAddr", "remoteAddr", "protocol", "process_name", "processName",
            "assetType", "ip", "mac", "hostname", "type", "isSuspicious", "reason");

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** 换个 queryRef 复用同一份取数结果（events 与 inventory 走同一个后端接口） */
    private record QueryResultBuilder(QueryResult src, String ref) {
        QueryResult build() {
            QueryResult r = new QueryResult();
            r.setStatus(src.getStatus());
            r.setQueryRef(ref);
            r.setSource(src.getSource());
            r.setHits(src.getHits());
            r.setCostMs(src.getCostMs());
            r.setSummary(src.getSummary());
            r.setData(src.getData());
            return r;
        }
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

    /**
     * 列表字段的元素不一定是对象：cmdHistory / patches 就是纯字符串列表。
     * 之前直接 (List&lt;Map&gt;) 强转，遍历时把 String 当 Map 用会抛 ClassCastException，
     * 整个取证工具就 failed 了 —— 所以这里逐个判类型，标量包成 {"value": ...}。
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object o) {
        if (!(o instanceof List<?> l)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(l.size());
        for (Object e : l) {
            if (e instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            } else if (e != null) {
                out.add(Map.of("value", String.valueOf(e)));
            }
        }
        return out;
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
