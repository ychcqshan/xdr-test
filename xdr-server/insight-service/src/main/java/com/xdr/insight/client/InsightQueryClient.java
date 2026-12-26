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

    /**
     * 全量终端的 agentId → 主机名/IP/单位映射。
     *
     * <p>为什么需要这个：告警表里<b>只有 agentId，没有主机名</b>。研判队列如果只显示
     * {@code AGENT-C5A18802691D425F}，值班人员得先去资产页搜一遍才知道是哪台机器——
     * 而他打开队列的目的就是"快速决定看哪条"，多这一步等于把效率还回去了。
     *
     * <p>一次拉全量（实测 36 台、单页可取完）比逐台查详情便宜得多：
     * 逐台查是 N 次往返，这里固定 1 次。
     */
    public QueryResult assetDirectory() {
        long t0 = System.currentTimeMillis();
        // size 取 500：覆盖当前规模且留出增长余量；真超了也只是映射表少几台，
        // 页面会退回显示 agentId，不影响研判本身。
        Map<String, Object> data = getMap(assetUrl + "/api/v1/assets?page=1&size=500");
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("t.asset.directory", "asset-service", cost, "取终端目录失败");
        }
        List<Map<String, Object>> records = castList(data.get("records"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : records) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", r.get("agentId"));
            m.put("hostname", r.get("hostname"));
            m.put("ipAddress", r.get("ipAddress"));
            m.put("osType", r.get("osType"));
            m.put("status", r.get("status"));
            m.put("unitLevel1", r.get("unitLevel1"));
            m.put("unitLevel2", r.get("unitLevel2"));
            m.put("unitLevel3", r.get("unitLevel3"));
            m.put("unitLevel4", r.get("unitLevel4"));
            out.add(m);
        }
        return QueryResult.ok("t.asset.directory", "asset-service", out.size(), cost,
                "共 " + out.size() + " 台终端", out);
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

    /**
     * 周期外联分析：把"是否固定心跳"这类判断从模型手里拿回来，用数据算。
     * <p>
     * 判定依据（全部来自库内聚合，不含猜测）：
     * <ul>
     *   <li>覆盖率 = 该对端出现的批次数 / 时间窗内总批次数 —— 接近 1 说明长期挂着</li>
     *   <li>端口固定数 = 1 且为公网非标准端口 —— 心跳常用单端口长连接</li>
     *   <li>每次连接数极差小 —— 载荷稳定，不像人用浏览器</li>
     * </ul>
     * 三个条件同时满足才标"疑似固定周期外联"，否则只报事实不贴标签。
     */
    public QueryResult trafficPeers(String agentId, int hours, int minBatches) {
        long t0 = System.currentTimeMillis();
        // 封顶 72 小时：外联聚合要扫时间窗内全部 TRAFFIC 明细（7 天约 20 万行，实测 6s+），
        // 168 小时会超过下游读超时，表现成"资产服务无响应"——比取不到更糟，因为模型会当成故障。
        int h = clamp(hours, 1, 72);
        int mb = clamp(minBatches, 1, 20);
        Map<String, Object> data = getMap(assetUrl + "/api/v1/assets/" + agentId
                + "/traffic-peers?hours=" + h + "&minBatches=" + mb + "&limit=20");
        long cost = System.currentTimeMillis() - t0;
        if (data == null) {
            return QueryResult.failed("t.asset.beacon", "asset-service", cost,
                    "外联聚合失败（资产服务无响应）");
        }
        int total = (int) num(data.get("totalBatches"));
        List<Map<String, Object>> peers = castList(data.get("peers"));
        if (peers.isEmpty()) {
            return QueryResult.ok("t.asset.beacon", "asset-service", 0, cost,
                    "最近 " + h + " 小时内没有出现在 " + mb + " 个以上采集批次的反复外联"
                            + "（总批次 " + total + "；不代表没有一次性外联）",
                    Map.of("hours", h, "totalBatches", total, "peers", List.of()));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> suspects = new ArrayList<>();
        for (Map<String, Object> p : peers) {
            String ip = str(p.get("dstIp"));
            int batches = (int) num(p.get("batches"));
            int portCount = (int) num(p.get("portCount"));
            int minPort = (int) num(p.get("minPort"));
            int maxPort = (int) num(p.get("maxPort"));
            long minCount = num(p.get("minCount"));
            long maxCount = num(p.get("maxCount"));
            double cover = total > 0 ? (double) batches / total : 0;
            boolean publicIp = !isPrivateIp(ip);
            boolean fixedPort = portCount == 1;
            boolean oddPort = fixedPort && !COMMON_PORTS.contains(String.valueOf(minPort));
            // 判定口径（宁可漏报也不要贴错标签）：
            // 覆盖率≥90%（几乎每个采集批次都在）+ 公网 + 单端口固定 + 该端口非标准端口。
            // 心跳的典型形态就是"一个非标准端口常年挂着"，而浏览器/更新器的端口每次都不一样，
            // 或落在 443/80/53 这类标准端口上 —— 靠这两条就能把绝大多数噪声排除掉。
            boolean suspect = cover >= 0.9 && publicIp && oddPort;
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("ip", ip);
            one.put("batches", batches);
            one.put("coverage", Math.round(cover * 100) + "%");
            one.put("port", fixedPort ? String.valueOf(minPort) : (minPort + "~" + maxPort + "/" + portCount + "个"));
            one.put("public", publicIp);
            one.put("countPerBatch", minCount == maxCount ? String.valueOf(minCount) : minCount + "~" + maxCount);
            one.put("firstTs", short2(str(p.get("firstTs"))));
            one.put("lastTs", short2(str(p.get("lastTs"))));
            if (suspect) {
                one.put("suspect", "覆盖率 " + Math.round(cover * 100) + "% + 公网单端口 "
                        + minPort + "（非标准端口）→ 疑似固定周期外联");
                suspects.add(ip + ":" + minPort);
            }
            if (out.size() < 10) {
                out.add(one);
            }
        }
        String summary = "最近 " + h + " 小时共 " + total + " 个采集批次，反复外联对端 "
                + peers.size() + " 个"
                + (suspects.isEmpty()
                        ? "，未见「覆盖率≥90% + 公网非标准端口固定」的对端"
                        : "；疑似固定周期外联 " + suspects.size() + " 个（" + String.join("、", suspects) + "）");
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("hours", h);
        pack.put("totalBatches", total);
        pack.put("peers", out);
        pack.put("rule", "覆盖率≥90% 且 对端为公网 且 全程单一非标准端口 → 判疑似固定周期外联");
        pack.put("note", "batches 是出现在几个采集批次，不是精确间隔；未命中规则的只代表「没有证据」，"
                + "不代表「正常」；标准端口（80/443/53 等）的长连接不在此规则内");
        return QueryResult.ok("t.asset.beacon", "asset-service", peers.size(), cost, summary, pack);
    }

    /**
     * 最近事件：DNS / TRAFFIC / LOGIN / USB。
     * <p>
     * 与 {@link #assetInventory} 的差别：这里不只给明细，还先做一层**确定性聚合**再交给模型。
     * 原因很实际 —— TRAFFIC 有二十万条，一次只回灌 80 条抽样；模型拿 80 条既算不出"去重对端几个"，
     * 也判断不了"是不是固定周期"。数字类判断（去重数、公网/内网、非标准端口、时间跨度）
     * 交给代码算，模型只负责解释语义，这样它才可能说出"这条外联可疑/不可疑"而不是"数据未取到"。
     */
    public QueryResult assetEvents(String agentId, String type, int limit) {
        long t0 = System.currentTimeMillis();
        String t = type == null || type.isBlank() ? "DNS" : type.trim().toUpperCase();
        int n = clamp(limit, 1, 80);
        List<Map<String, Object>> list = getList(assetUrl + "/api/v1/assets/" + agentId
                + "/events?type=" + t + "&limit=" + n);
        long cost = System.currentTimeMillis() - t0;
        if (list == null) {
            return QueryResult.failed("t.asset.events", "asset-service", cost,
                    "取 " + t + " 事件失败（资产服务无响应）");
        }
        if (list.isEmpty()) {
            return QueryResult.ok("t.asset.events", "asset-service", 0, cost,
                    "该终端没有上报 " + t + " 事件（可能是系统不支持该采集项，或采集任务尚未运行）",
                    List.of());
        }
        String from = null;
        String to = null;
        for (Map<String, Object> row : list) {
            String ts = eventTime(row);
            if (ts.isEmpty()) {
                continue;
            }
            if (from == null || ts.compareTo(from) < 0) {
                from = ts;
            }
            if (to == null || ts.compareTo(to) > 0) {
                to = ts;
            }
        }
        String window = (from == null ? "" : "时间范围 " + short2(from) + " ~ " + short2(to) + "，")
                + "本次抽样 " + list.size() + " 条";
        if ("TRAFFIC".equals(t)) {
            return trafficEvents(list, window, cost);
        }
        if ("DNS".equals(t)) {
            return dnsEvents(list, window, cost);
        }
        return plainEvents(t, list, window, cost);
    }

    /** TRAFFIC：按对端聚合 —— 谁被连得最多、走什么端口、是不是公网非标准端口 */
    private QueryResult trafficEvents(List<Map<String, Object>> list, String window, long cost) {
        Map<String, Integer> hits = new LinkedHashMap<>();
        Map<String, java.util.Set<String>> ports = new LinkedHashMap<>();
        Map<String, java.util.Set<String>> stamps = new LinkedHashMap<>();
        Map<String, Integer> byProto = new LinkedHashMap<>();
        for (Map<String, Object> row : list) {
            String dst = str(row.get("dstIp"));
            String ip = dst.isBlank() ? str(row.get("srcIp")) : dst;
            if (ip.isBlank()) {
                continue;
            }
            int c = (int) Math.max(1, num(row.get("count")));
            hits.merge(ip, c, Integer::sum);
            ports.computeIfAbsent(ip, k -> new java.util.LinkedHashSet<>()).add(str(row.get("dstPort")));
            String ts = eventTime(row);
            if (!ts.isEmpty()) {
                stamps.computeIfAbsent(ip, k -> new java.util.LinkedHashSet<>()).add(ts);
            }
            byProto.merge(protoName(num(row.get("protocol"))), c, Integer::sum);
        }
        if (hits.isEmpty()) {
            return QueryResult.ok("t.asset.events", "asset-service", list.size(), cost,
                    "TRAFFIC " + window + "，但记录里没有可识别的对端地址（上报字段与预期不符）",
                    eventPack(window, null, null, sample(list, 6)));
        }
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(hits.entrySet());
        ranked.sort((a, b) -> b.getValue() - a.getValue());
        List<Map<String, Object>> peers = new ArrayList<>();
        int pub = 0;
        List<Map<String, Object>> odd = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ranked) {
            String ip = e.getKey();
            java.util.Set<String> ps = ports.getOrDefault(ip, java.util.Set.of());
            java.util.Set<String> ss = stamps.getOrDefault(ip, java.util.Set.of());
            boolean publicIp = !isPrivateIp(ip);
            if (publicIp) {
                pub++;
            }
            boolean nonStandard = publicIp && ps.stream().anyMatch(p -> !COMMON_PORTS.contains(p));
            if (nonStandard && odd.size() < 4) {
                odd.add(peerRow(ip, e.getValue(), ps, ss.size(), false));
            }
            if (peers.size() < 8) {
                peers.add(peerRow(ip, e.getValue(), ps, ss.size(), nonStandard));
            }
        }
        String summary = "TRAFFIC " + window + "；去重对端 " + ranked.size() + " 个（公网 " + pub + " 个"
                + (odd.isEmpty() ? "，未见公网非标准端口" : "，其中 " + odd.size() + " 个走公网非标准端口") + "）";
        Map<String, Object> pack = eventPack(window, byProto, peers, sample(list, 6));
        if (!odd.isEmpty()) {
            pack.put("nonStandardPeers", odd);
        }
        return QueryResult.ok("t.asset.events", "asset-service", list.size(), cost, summary, pack);
    }

    /** DNS：域名命中次数 + 确定性可疑特征（随机串 / 可疑后缀 / 单标签），不含猜测 */
    private QueryResult dnsEvents(List<Map<String, Object>> list, String window, long cost) {
        Map<String, Integer> hits = new LinkedHashMap<>();
        Map<String, java.util.Set<String>> stamps = new LinkedHashMap<>();
        for (Map<String, Object> row : list) {
            String d = firstStr(row, "querydnsname", "domain", "dnsName", "name");
            if (d.isBlank()) {
                continue;
            }
            d = d.toLowerCase().trim();
            hits.merge(d, 1, Integer::sum);
            String ts = eventTime(row);
            if (!ts.isEmpty()) {
                stamps.computeIfAbsent(d, k -> new java.util.LinkedHashSet<>()).add(ts);
            }
        }
        if (hits.isEmpty()) {
            return QueryResult.ok("t.asset.events", "asset-service", list.size(), cost,
                    "DNS " + window + "，但记录里没有域名字段（上报字段与预期不符）",
                    eventPack(window, null, null, sample(list, 6)));
        }
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(hits.entrySet());
        ranked.sort((a, b) -> b.getValue() - a.getValue());
        List<Map<String, Object>> top = new ArrayList<>();
        List<Map<String, Object>> suspect = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ranked) {
            String why = dnsSuspect(e.getKey());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("domain", e.getKey());
            one.put("hits", e.getValue());
            int sc = stamps.getOrDefault(e.getKey(), java.util.Set.of()).size();
            if (sc > 1) {
                one.put("batches", sc); // 出现在多个采集批次 = 反复解析，非一次性访问
            }
            if (!why.isEmpty()) {
                one.put("suspect", why);
                if (suspect.size() < 5) {
                    suspect.add(one);
                }
            }
            if (top.size() < 10) {
                top.add(one);
            }
        }
        String summary = "DNS " + window + "；去重域名 " + ranked.size() + " 个"
                + (suspect.isEmpty() ? "，未见随机串或可疑后缀域名" : "，其中 " + suspect.size()
                        + " 个命中可疑特征（随机串/可疑后缀/单标签）");
        Map<String, Object> pack = eventPack(window, null, null, sample(list, 6));
        pack.put("topDomains", top);
        if (!suspect.isEmpty()) {
            pack.put("suspectDomains", suspect);
        }
        return QueryResult.ok("t.asset.events", "asset-service", list.size(), cost, summary, pack);
    }

    /** LOGIN / USB 等：按能识别的维度聚合，保持通用 */
    private QueryResult plainEvents(String t, List<Map<String, Object>> list, String window, long cost) {
        Map<String, Integer> hits = new LinkedHashMap<>();
        for (Map<String, Object> row : list) {
            String k = firstStr(row, "userName", "username", "name", "deviceId", "status");
            if (k.isBlank()) {
                continue;
            }
            hits.merge(k, 1, Integer::sum);
        }
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>(hits.entrySet());
        ranked.sort((a, b) -> b.getValue() - a.getValue());
        List<Map<String, Object>> top = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ranked) {
            if (top.size() >= 8) {
                break;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("key", e.getKey());
            one.put("hits", e.getValue());
            top.add(one);
        }
        Map<String, Object> pack = eventPack(window, null, null, sample(list, 6));
        if (!top.isEmpty()) {
            pack.put("topItems", top);
        }
        String summary = t + " " + window + "；去重对象 " + ranked.size() + " 个";
        return QueryResult.ok("t.asset.events", "asset-service", list.size(), cost, summary, pack);
    }

    private static Map<String, Object> eventPack(String window, Object byProto,
            List<Map<String, Object>> peers, List<Map<String, Object>> samples) {
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("window", window);
        if (byProto != null) {
            pack.put("byProtocol", byProto);
        }
        if (peers != null) {
            pack.put("topPeers", peers);
        }
        pack.put("samples", samples);
        // 抽样说明必须写清楚：模型很容易把 80 条抽样当成全量，进而断言"只连过这几个地址"
        pack.put("sampleNote", "samples 为按采集时间倒序的抽样明细，非全量；去重统计基于本次抽样");
        return pack;
    }

    private static Map<String, Object> peerRow(String ip, int hits, java.util.Set<String> ports,
            int batches, boolean nonStandard) {
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("ip", ip);
        one.put("hits", hits);
        if (!ports.isEmpty()) {
            one.put("ports", String.join("/", ports));
        }
        if (batches > 1) {
            one.put("batches", batches);
        }
        one.put("public", !isPrivateIp(ip));
        if (nonStandard) {
            one.put("nonStandardPort", true);
        }
        return one;
    }

    private static List<Map<String, Object>> sample(List<Map<String, Object>> list, int n) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : list) {
            if (out.size() >= n) {
                break;
            }
            out.add(slim(row));
        }
        return out;
    }

    /** 事件时间里扫一遍候选字段：不同采集项的字段名不统一（timestamp / loginTime / lastSeen） */
    private static String eventTime(Map<String, Object> row) {
        return firstStr(row, "timestamp", "loginTime", "lastSeen", "occurTime", "time");
    }

    private static String firstStr(Map<String, Object> row, String... keys) {
        for (String k : keys) {
            Object v = row.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v);
            }
        }
        return "";
    }

    private static String short2(String ts) {
        String s = ts.replace('T', ' ');
        int dot = s.indexOf('.');
        if (dot > 0) {
            s = s.substring(0, dot);
        }
        return s.length() > 19 ? s.substring(0, 19) : s;
    }

    private static String protoName(long proto) {
        return switch ((int) proto) {
            case 6 -> "TCP";
            case 17 -> "UDP";
            case 1 -> "ICMP";
            default -> proto > 0 ? String.valueOf(proto) : "未知";
        };
    }

    private static final java.util.Set<String> COMMON_PORTS = java.util.Set.of(
            "80", "443", "53", "22", "3389", "8080", "8443", "123", "445", "25", "110", "143",
            "587", "993", "995", "3306", "6379", "8000", "8001", "8002", "8003", "8004", "8005",
            "8006", "8007", "8008", "135", "139", "389", "636", "1723", "5060", "8888", "3128");

    /** 内网/保留地址判定：公网对端才值得追情报，内网对端多半是横向或代理 */
    private static boolean isPrivateIp(String ip) {
        if (ip == null || ip.isBlank()) {
            return true;
        }
        String[] p = ip.split("\\.");
        if (p.length != 4) {
            return true; // 非 IPv4 一律按"非公网"处理，不当成可疑外联
        }
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31)
                    || (a == 169 && b == 254) || a == 0 || a >= 224;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /**
     * DNS 可疑特征判定：只报确定性的形态特征，不猜业务含义。
     * 模型拿到"随机串/可疑后缀"这类标注后才有依据说"可疑"，否则它只能回避。
     */
    private static String dnsSuspect(String d) {
        if (d == null || d.isBlank()) {
            return "";
        }
        if (!d.contains(".")) {
            return "单标签域名（无顶级域，常见于 DGA 或内网探测）";
        }
        for (String tld : SUSPECT_TLDS) {
            if (d.endsWith(tld)) {
                return "可疑顶级域 " + tld;
            }
        }
        String label = d.substring(0, d.indexOf('.'));
        if (label.length() >= 16) {
            long digits = label.chars().filter(Character::isDigit).count();
            long letters = label.chars().filter(Character::isLetter).count();
            if (digits >= 4 && letters >= 6) {
                return "首段标签 " + label.length() + " 字符且字母数字混排（疑似随机串/DGA）";
            }
        }
        if (d.length() >= 48) {
            return "域名总长 " + d.length() + " 字符（异常长）";
        }
        return "";
    }

    private static final List<String> SUSPECT_TLDS = List.of(
            ".onion", ".bit", ".top", ".xyz", ".tk", ".ml", ".ga", ".cf", ".gq", ".cyou", ".icu");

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
            // Linux 专属提权面：Windows 侧没有这些维度，缺失时是空列表而不是错误。
            // 只取"可疑项"给模型：正常的 SUID 有几十条、内核模块几十条，
            // 全量灌进去既吃 token 又会淹没真正要研判的那几条。
            m.put("kernelModules", suspiciousOnly(persistence.get("kernelModules"), 10));
            m.put("suidFiles", suspiciousOnly(persistence.get("suidFiles"), 10));
            m.put("sudoers", suspiciousOnly(persistence.get("sudoers"), 10));
            m.put("sshConfig", suspiciousOnly(persistence.get("sshConfig"), 10));
            m.put("loginFailures", trimList(castList(persistence.get("loginFailures")), 10));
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
            // 汇总口径按平台自适应：Linux 上没有"计划任务"这个概念（对应的是 cron），
            // 也没有注册表。原实现只数 scheduledTasks 并在为 0 时提示"系统不支持"，
            // 在 Linux 上会稳定输出误导性结论。
            Map<String, Object> latestSummary = out.get(0).get("summary") instanceof Map<?, ?> sm
                    ? castMap(sm) : Map.of();
            String osType = String.valueOf(latestSummary.getOrDefault("osType", ""));
            boolean linux = osType.toLowerCase().contains("linux");
            int suidHits = 0, moduleHits = 0, bruteForce = 0;
            for (Map<String, Object> one : out) {
                suidHits += one.get("suidFiles") instanceof List<?> l1 ? l1.size() : 0;
                moduleHits += one.get("kernelModules") instanceof List<?> l2 ? l2.size() : 0;
                bruteForce += one.get("loginFailures") instanceof List<?> l3 ? l3.size() : 0;
            }
            StringBuilder sb = new StringBuilder();
            sb.append("共 ").append(reports).append(" 份取证报告，以下为最新 ")
                    .append(out.size()).append(" 份的明细；");
            if (linux) {
                sb.append("平台=").append(osType.isBlank() ? "Linux" : osType)
                        .append("，cron/开机脚本合计 ").append(taskCount).append(" 条")
                        .append("，可疑内核模块 ").append(moduleHits).append(" 个")
                        .append("，可疑 SUID/SGID ").append(suidHits).append(" 个")
                        .append("，高频爆破来源 ").append(bruteForce).append(" 个");
            } else {
                sb.append("计划任务合计 ").append(taskCount).append(" 条");
            }
            if (taskCount == 0) {
                sb.append(linux
                        ? "（未取到 cron/开机脚本，可能权限不足或该发行版不使用 cron，不代表没有持久化项）"
                        : "（该终端所在系统不支持计划任务采集，或采集未成功，不代表没有可持久化项）");
            }
            // 采集缺口必须进入模型上下文：否则模型会把"没采到"读成"没有问题"，
            // 给出"该主机安全"这种与事实相反的结论。
            Object degraded = latestSummary.get("degraded");
            if (degraded instanceof List<?> dl && !dl.isEmpty()) {
                sb.append("；本次采集能力缺口（这些维度无数据不等于无异常）：").append(dl);
            }
            summary = sb.toString();
        }
        return QueryResult.ok("t.asset.forensics", "asset-service", out.size(), cost, summary, out);
    }

    /** 先读顶层（兼容旧上报格式），没有再读 persistence 字典 */
    private static List<Map<String, Object>> firstList(Map<String, Object> top,
            Map<String, Object> nested, String key) {
        List<Map<String, Object>> a = castList(top.get(key));
        return a.isEmpty() ? castList(nested.get(key)) : a;
    }

    /**
     * 只保留 isSuspicious=true 的条目并截断。
     *
     * 用于 Linux 提权面这类"总量大、可疑少"的维度：一台服务器正常有几十个内核模块、
     * 几十个 SUID 二进制，全量喂给模型会让摘要变成"这里有 47 个 SUID 文件"这种
     * 没有信息量的话，而真正异常的 1 条反而被稀释掉。
     */
    private static List<Map<String, Object>> suspiciousOnly(Object raw, int limit) {
        List<Map<String, Object>> all = castList(raw);
        if (all.isEmpty()) {
            return all;
        }
        List<Map<String, Object>> hit = new ArrayList<>();
        for (Map<String, Object> it : all) {
            Object flag = it.get("isSuspicious");
            boolean suspicious = flag instanceof Boolean b && b;
            if (suspicious) {
                hit.add(it);
                if (hit.size() >= limit) {
                    break;
                }
            }
        }
        return hit;
    }

    /** 告警检索：可按终端、等级、状态过滤 */
    public QueryResult alertPage(String agentId, String level, String status, int size) {
        return alertPage(agentId, level, status, 1, size);
    }

    /**
     * 分页版告警检索。
     *
     * <p>为什么需要 page 参数：接口把 size 夹在 50 以内，而主动扫描是按终端聚合的。
     * 如果只能取第一页，一旦全网待处置告警超过 50 条（线上是常态），
     * 扫描就只能看见"createdAt 最新的那一批"，队列会系统性漏掉其他终端 ——
     * 而且不报错，表现为"今天需要研判的机器特别少"，极难发现。
     */
    public QueryResult alertPage(String agentId, String level, String status, int page, int size) {
        long t0 = System.currentTimeMillis();
        StringBuilder url = new StringBuilder(threatUrl).append("/api/v1/alerts?page=")
                .append(Math.max(1, page)).append("&size=")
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

    /**
     * 明细裁剪时优先保留的字段。
     * <p>
     * 事件类（TRAFFIC / DNS / LOGIN / USB）的字段必须在这里出现：这份白名单是"命中即保留、
     * 命中 12 个就停"的语义，一旦事件字段不在表内，TRAFFIC 记录里只剩 protocol，
     * 目的 IP、端口、次数、时间戳全被裁掉 —— 模型看到的就是"仅有协议号 6/17"，
     * 于是永远无法判断外联性质和周期。这是"取到了却取不出来"的典型，不是探针没采。
     */
    private static final List<String> KEEP_FIELDS = List.of(
            // 通用
            "timestamp", "time", "loginTime", "lastSeen", "occurTime",
            // 软件 / 进程 / 服务
            "name", "displayName", "taskName", "version", "publisher", "installDate",
            "pid", "username", "userName", "path", "executablePath", "cmdline", "commandLine",
            "createTime", "status", "state", "enabled", "trigger", "action", "argument",
            "lastRunTime", "nextRunTime",
            // 网络连接 / 流量
            "srcIp", "dstIp", "srcPort", "dstPort", "protocol", "count", "sessions",
            "localAddr", "remoteAddr", "process_name", "processName",
            // DNS
            "querydnsname", "domain", "dnsName", "queryType",
            // 登录 / 外设
            "host", "terminal", "deviceId", "class",
            // 台账
            "assetType", "ip", "mac", "hostname", "type", "isSuspicious", "reason");

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------------- 内部工具 ----------------
    /**
     * REST 返回统一是 {code,message,data}，这里只取内层 data。
     *
     * <p>必须传 {@link java.net.URI} 而不是 {@code String}：{@code exchange(String,...)}
     * 会走 {@code UriTemplateHandler}，把调用方**已经 URLEncoder 过**的 {@code %E4%BA%BA}
     * 当成普通字符再编一次 → {@code %25E4%25BA%25BA}，下游解出来是字面量
     * {@code "%E4%BA%BA..."}。中文关键词检索（{@code assetOptions} / {@code assetSearch}）
     * 会因此恒定命中 0 条，且不报错、只表现为"搜不到"。
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> getMap(String url) {
        try {
            ResponseEntity<Map<String, Object>> resp = restTemplate.exchange(
                    java.net.URI.create(url), HttpMethod.GET, null,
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
