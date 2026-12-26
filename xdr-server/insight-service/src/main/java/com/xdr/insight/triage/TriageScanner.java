package com.xdr.insight.triage;

import com.xdr.insight.client.InsightQueryClient;
import com.xdr.insight.core.QueryResult;
import com.xdr.insight.mapper.TriageItemMapper;
import com.xdr.insight.model.TriageItem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 主动发现：定时扫一遍告警与取证，把值得看的项放进研判队列。
 *
 * <p>这一步**不调用大模型**。原因是成本与稳定性：
 * <ul>
 *   <li>Deterministic first —— 先用规则把"确定不值得看"的项筛掉（Databricks 的
 *       做法是确定性过滤先砍掉 30%~95% 的量），只有剩下的才值得花模型预算；</li>
 *   <li>排序不需要模型。Microsoft RCT 证明收益 83% 来自排序，而排序本身就是
 *       可解释的加权计算——用模型做这件事既慢又不可复现。</li>
 * </ul>
 * 模型只在下一步（{@link TriageRunner}）对入队项做研判。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TriageScanner {

    private final InsightQueryClient query;
    private final TriageItemMapper mapper;

    /** 一次扫描最多入队多少条，防止某个终端刷出上千条把队列淹掉 */
    private static final int MAX_PER_SCAN = 40;

    /** 告警分页参数：接口单页上限就是 50，写大了会被静默夹回 50 */
    private static final int PAGE_SIZE = 50;

    /** 最多翻多少页、最多抓多少行。两者任一到达即停，避免告警风暴时把接口拖垮 */
    private static final int MAX_ALERT_PAGES = 10;
    private static final int MAX_ALERT_ROWS = 400;

    /**
     * 扫描并按优先级入队。
     *
     * @return 本次入队/更新的条数
     */
    public int scan() {
        // 按终端聚合告警：单机待处置量 + 最高等级，是排序的主要输入。
        // 用 alert.stats 的 by-unit 拿单位分布不解决问题（那是按单位，不是按终端）。
        // 这里逐终端取，数量由 MAX_PER_SCAN 兜住。
        Map<String, HostAgg> hosts = collectHostAggregates();
        if (hosts.isEmpty()) {
            log.info("主动研判扫描：未发现需要入队的终端");
            return 0;
        }

        int n = 0;
        for (Map.Entry<String, HostAgg> e : hosts.entrySet()) {
            if (n >= MAX_PER_SCAN) {
                break;
            }
            HostAgg h = e.getValue();
            if (h.pendingAlerts <= 0 && h.suspiciousFindings <= 0) {
                // 没待处置告警、取证也没发现异常：不必进队列。
                // 注意"没数据"和"没问题"不同——hasTelemetry=false 的仍要入队。
                if (h.hasTelemetry) {
                    continue;
                }
            }

            PriorityScorer.Features f = toFeatures(h);
            int score = PriorityScorer.score(f);
            List<PriorityScorer.Part> parts = PriorityScorer.breakdown(f);

            TriageItem item = new TriageItem();
            item.setId(UUID.randomUUID().toString());
            item.setAgentId(h.agentId);
            item.setHostName(h.hostName);
            item.setSubjectType("HOST");
            item.setSubjectRef(h.agentId);
            item.setSubjectTitle(titleOf(h));
            item.setPriorityScore(score);
            item.setPriorityBasis(basisOf(parts));
            item.setRiskLevel(PriorityScorer.riskLevel(score));
            item.setTriageRule(ruleOf(h));
            // 单位快照取自终端目录（资产库的 unitLevel1~4）。取不到就是 null，
            // 前端会有兜底展示，不会因此崩掉。
            item.setUnitLevel1(h.unitLevel1);
            item.setUnitLevel2(h.unitLevel2);
            item.setUnitLevel3(h.unitLevel3);
            item.setUnitLevel4(h.unitLevel4);

            try {
                mapper.upsert(item);
                n++;
            } catch (Exception ex) {
                log.warn("入队失败 agent={}: {}", h.agentId, ex.getMessage());
            }
        }
        log.info("主动研判扫描完成：聚合 {} 台终端，入队/更新 {} 条", hosts.size(), n);
        return n;
    }

    /**
     * 聚合每台终端的特征。
     *
     * <p>为什么按终端而不是按告警聚合：研判的单位是"这台机器有没有事"，
     * 不是"这条告警是不是误报"。142 条同一台机器刷出来的告警，对分析师来说
     * 只有一件工作需要做——所以队列里必须合成一条。
     * 这也是 Databricks 教训的反面：按源逐条研判会产生大量重复劳动。
     *
     * <p><b>字段名必须与 InsightQueryClient.alertPage 的输出对齐</b>（不是与数据库列对齐）。
     * 该方法是投影过的：{@code hostname} 而非 hostName、{@code threatType} 而非 alertType、
     * {@code occurTime}（已回退到 createdAt）。写错名字不会报错，只会恒取到 null，
     * 表现为"所有终端都没有主机名、没有攻击手法"——看起来像数据质量问题，实为代码缺陷。
     */
    private Map<String, HostAgg> collectHostAggregates() {
        Map<String, HostAgg> out = new LinkedHashMap<>();

        // 先取终端目录：告警表只有 agentId，没有主机名。
        // 不补这一步的话，队列里全是 AGENT-xxx 机器码，人对不上是哪台机器。
        Map<String, Map<String, Object>> directory = loadDirectory();

        // 分页抓取：接口把 size 夹在 50 以内，只取第一页会在全网告警超过 50 条时
        // 系统性漏掉终端（线上就是这个量级）。抓满 MAX_ALERT_ROWS 或抓到空页为止。
        int fetched = 0;
        for (int page = 1; page <= MAX_ALERT_PAGES && fetched < MAX_ALERT_ROWS; page++) {
            QueryResult alerts = query.alertPage(null, null, "NEW", page, PAGE_SIZE);
            if (alerts == null || alerts.getData() == null) {
                break;
            }
            List<Map<String, Object>> rows = rowsOf(alerts);
            if (rows.isEmpty()) {
                break;
            }
            for (Map<String, Object> row : rows) {
                String agentId = str(row.get("agentId"));
                if (agentId == null || agentId.isBlank()) {
                    continue;
                }
                HostAgg h = out.computeIfAbsent(agentId, k -> new HostAgg(k));
                h.pendingAlerts++;
                // 告警行的 hostname 基本恒为 null（表里没这列），主机名从终端目录补。
                h.hostName = firstNonNull(h.hostName, str(row.get("hostname")));

                String level = str(row.get("level"));
                if (compareLevel(level, h.severity) > 0) {
                    h.severity = level;
                }
                // 同一类告警反复出现 → 说明持续存在。重复计数用于排序，
                // 也是"禁止自动关闭"的依据之一。
                String type = str(row.get("threatType"));
                if (type != null && !type.isBlank()) {
                    h.typeCounts.merge(type, 1, Integer::sum);
                }
                // 攻击手法：告警表没有独立 tactic 列，只有 threatType + 标题。
                // 这里不臆造 tactic，改为记录"不同威胁类型的种数"作为攻击面广度的近似，
                // 由 toFeatures 映射到 tacticCount。宁可少一个信号，也不要编一个。
                String oc = str(row.get("occurTime"));
                if (oc != null) {
                    h.lastSeenHours = Math.min(h.lastSeenHours, hoursSince(oc));
                }
            }
            fetched += rows.size();
            if (rows.size() < PAGE_SIZE) {
                break;   // 最后一页
            }
        }

        // 取证只对"已经值得看"的终端取：逐台调用深度取证接口是重操作（要回查历史报告）。
        // 顺便把 tacticCount 用威胁类型种数补齐——聚合完成后再算，避免循环内重复计算。
        for (HostAgg h : out.values()) {
            h.tacticCount = h.typeCounts.size();
            // 用目录补主机名 / IP / 单位：告警侧没有这些字段
            Map<String, Object> info = directory.get(h.agentId);
            if (info != null) {
                h.hostName = firstNonNull(h.hostName, str(info.get("hostname")));
                h.ipAddress = str(info.get("ipAddress"));
                h.unitLevel1 = str(info.get("unitLevel1"));
                h.unitLevel2 = str(info.get("unitLevel2"));
                h.unitLevel3 = str(info.get("unitLevel3"));
                h.unitLevel4 = str(info.get("unitLevel4"));
            }
            if (worthForensics(h)) {
                enrichWithForensics(h);
            }
            // 兜底：目录没取到、告警也没有主机名时，至少用 agentId 顶上。
            // 否则标题会变成 "null（192.168.x.x）：待处置告警 3 条"，
            // 比显示机器码更糟——人看不出这是什么。
            if (h.hostName == null || h.hostName.isBlank()) {
                h.hostName = h.agentId;
            }
        }
        return out;
    }

    /** 拉一次终端目录建成 agentId → 资产信息 的映射。失败时返回空表，队列仍可生成 */
    private Map<String, Map<String, Object>> loadDirectory() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        try {
            QueryResult dir = query.assetDirectory();
            if (dir == null) {
                return out;
            }
            for (Map<String, Object> row : rowsOf(dir)) {
                String id = str(row.get("agentId"));
                if (id != null && !id.isBlank()) {
                    out.put(id, row);
                }
            }
        } catch (Exception e) {
            // 目录取不到不能阻断扫描：只是队列里显示机器码而已，比整轮扫描失败好。
            log.warn("终端目录获取失败，本轮队列将缺少主机名：{}", e.getMessage());
        }
        return out;
    }

    /**
     * 是否值得花一次取证调用。
     *
     * <p>取证的目的是"找到告警之外的第二类证据"。如果一台终端只有 1 条低危告警、
     * 且是首次出现，取证报告里几乎不可能有威胁线索——为它付一次 HTTP 往返不划算。
     * 判据保守：只要有高危、重复出现、或量大，就去取。
     */
    private static boolean worthForensics(HostAgg h) {
        return rank(h.severity) >= 3                      // HIGH 及以上
                || h.pendingAlerts >= 5                   // 量已经上来了
                || h.typeCounts.values().stream().anyMatch(c -> c >= 3);  // 同类反复出现
    }

    /**
     * 解析深度取证报告，统计可疑项。
     *
     * <p>三个容易踩空的点，都在这里一次性处理掉：
     * <ol>
     *   <li>{@code QueryResult.getData()} 是 <b>报告列表</b>（逐小时快照），不是单个报告。
     *       直接 asMap 会恒得 null —— 早期写法就是这样，导致可疑项恒为 0，
     *       且因为不抛异常，看起来像"这台机器很干净"。</li>
     *   <li>只认最新一份快照。多份快照内容高度重合，累加会把同一个 cron 算成 N 个可疑项。</li>
     *   <li>字段名是 {@code kernelModules} / {@code scheduledTasks} / {@code loginFailures}，
     *       且这些列表里<b>已经是过滤后的可疑项</b>（客户端已做 suspiciousOnly）。
     *       所以直接取长度即可，不能再套一层"可疑"判断。</li>
     * </ol>
     */
    private void enrichWithForensics(HostAgg h) {
        QueryResult fr;
        try {
            fr = query.assetForensics(h.agentId);
        } catch (Exception e) {
            h.hasTelemetry = false;
            return;
        }
        List<Map<String, Object>> reports = fr == null ? List.of() : rowsOf(fr);
        if (reports.isEmpty()) {
            // 取不到取证数据：视为遥测缺失，入队并提高优先级（盲区更危险）
            h.forensicsChecked = true;
            h.hasTelemetry = false;
            return;
        }
        h.forensicsChecked = true;
        h.hasTelemetry = true;

        // 取 scanTime 最新的一份
        Map<String, Object> latest = reports.get(0);
        for (Map<String, Object> r : reports) {
            String a = str(r.get("scanTime"));
            String b = str(latest.get("scanTime"));
            if (a != null && (b == null || a.compareTo(b) > 0)) {
                latest = r;
            }
        }

        // 注意层级：assetForensics 已经把 persistence 里的明细拍平到了顶层，
        // 这里读到的是「已经过 suspiciousOnly 过滤」的列表，直接取长度即可。
        // 若按 persistence.kernelModules 去读，会因层级错位恒得 0 —— 不报错，只显示"很干净"。
        h.suspiciousFindings = sizeOf(latest.get("kernelModules"))
                + sizeOf(latest.get("suidFiles"))
                + sizeOf(latest.get("wmiSubscriptions"));
        // 计划任务不直接算可疑：正常机器也有十几条。只记数量，供 title 展示，
        // 不计入 suspiciousFindings，否则每台机器都会被判成"有可疑项"。
        h.scheduledTasks = sizeOf(latest.get("scheduledTasks"));

        // 采集缺口：degraded 非空说明这台机器的取证数据不完整。
        // 不完整时"没发现可疑"不能当作结论，必须让 TriageRunner 知道。
        Map<String, Object> summary = latest.get("summary") instanceof Map<?, ?> sm
                ? castMap(sm) : Map.of();
        Object degraded = summary.get("degraded");
        h.collectionDegraded = degraded instanceof List<?> dl && !dl.isEmpty();
        h.osType = str(summary.get("osType"));
    }

    private PriorityScorer.Features toFeatures(HostAgg h) {
        PriorityScorer.Features f = new PriorityScorer.Features();
        f.severity = h.severity;
        f.pendingAlerts = h.pendingAlerts;
        // 用"同类告警最大重复次数"近似"跨批次重复"：
        // 同一 type 在同一终端反复出现，本质就是重复上报。
        f.repeatBatches = h.typeCounts.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        f.tacticCount = h.tacticCount;
        f.suspiciousFindings = h.suspiciousFindings;
        f.affectedHosts = 1;
        f.hoursSinceLastSeen = h.lastSeenHours == Integer.MAX_VALUE ? 24 * 30 : h.lastSeenHours;
        // 采集缺口也算"遥测不可信"：数据缺一半时，看不到异常不代表没异常。
        // 这两件事在排序上是同一个信号——盲区比"看起来正常"更该排前面。
        // 但「没查过」不算缺口：那是我们为了省调用主动跳过的，不是数据本身有问题。
        f.hasTelemetry = !h.forensicsChecked || (h.hasTelemetry && !h.collectionDegraded);
        f.externallyExposed = false;
        return f;
    }

    private String titleOf(HostAgg h) {
        List<String> bits = new ArrayList<>();
        if (h.pendingAlerts > 0) {
            bits.add("待处置告警 " + h.pendingAlerts + " 条");
        }
        if (h.suspiciousFindings > 0) {
            bits.add("取证可疑项 " + h.suspiciousFindings + " 个");
        }
        if (h.scheduledTasks > 0) {
            bits.add("持久化项 " + h.scheduledTasks + " 条");
        }
        if (h.forensicsChecked && !h.hasTelemetry) {
            bits.add("遥测缺失");
        } else if (h.forensicsChecked && h.collectionDegraded) {
            bits.add("采集不完整");
        }
        String name = h.hostName == null ? h.agentId : h.hostName;
        // IP 放进来是为了让值班人员一眼确认"是我以为的那台"。主机名可能重名。
        String head = (h.ipAddress != null && !h.ipAddress.isBlank())
                ? name + "（" + h.ipAddress + "）"
                : name;
        return head + "：" + (bits.isEmpty() ? "待研判" : String.join("，", bits));
    }

    private String basisOf(List<PriorityScorer.Part> parts) {
        if (parts.isEmpty()) {
            return "无显著风险特征";
        }
        return parts.stream()
                .map(p -> p.reason() + (p.points() >= 0 ? " +" : " ") + p.points())
                .collect(Collectors.joining("；"));
    }

    private String ruleOf(HostAgg h) {
        if (h.forensicsChecked && !h.hasTelemetry) {
            return "TELEMETRY_MISSING";
        }
        if (h.suspiciousFindings > 0) {
            return "FORENSIC_FINDING";
        }
        if (h.rankSeverity() >= 3) {
            return "HIGH_SEVERITY";
        }
        if (h.pendingAlerts >= 10) {
            return "ALERT_VOLUME";
        }
        return "ALERT_PENDING";
    }

    private static List<Map<String, Object>> rowsOf(QueryResult qr) {
        Object d = qr.getData();
        List<Map<String, Object>> out = new ArrayList<>();
        if (d instanceof List<?> list) {
            for (Object o : list) {
                Map<String, Object> m = asMap(o);
                if (m != null) {
                    out.add(m);
                }
            }
        } else if (d instanceof Map<?, ?> m) {
            // 分页包装：{ records: [...] } 或 { list: [...] }
            for (String k : List.of("records", "list", "items", "rows", "data")) {
                Object v = m.get(k);
                if (v instanceof List<?> l) {
                    for (Object o : l) {
                        Map<String, Object> mm = asMap(o);
                        if (mm != null) {
                            out.add(mm);
                        }
                    }
                    break;
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    /** 列表长度；非列表或 null 一律 0。取证报告里的可疑项列表已经是过滤后的结果。 */
    private static int sizeOf(Object o) {
        return o instanceof List<?> l ? l.size() : 0;
    }

    private static int compareLevel(String a, String b) {
        return Integer.compare(rank(a), rank(b));
    }

    private static int rank(String level) {
        if (level == null) {
            return 0;
        }
        return switch (level.toUpperCase()) {
            case "CRITICAL" -> 4;
            case "HIGH" -> 3;
            case "MEDIUM" -> 2;
            case "LOW" -> 1;
            default -> 0;
        };
    }

    private static int hoursSince(String ts) {
        try {
            // 兼容三种实际出现的形态：
            //   "2026-12-26 12:00:00"            LocalDateTime 常规序列化
            //   "2026-12-26T12:00:00"            ISO
            //   "2026-12-26T12:00:00.123456789"  带纳秒（Jackson 默认，Windows 上实际见过带毫秒）
            String s = ts.trim().replace('T', ' ');
            // 先把小数秒切掉：不能在 19 位处截断，那样 "12:00:00.123" 会留下 "12:00:00.12" 解析失败
            int dot = s.indexOf('.');
            if (dot > 0) {
                s = s.substring(0, dot);
            }
            if (s.length() > 19) {
                s = s.substring(0, 19);
            }
            java.time.LocalDateTime t = java.time.LocalDateTime.parse(
                    s, java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            long m = java.time.Duration.between(t, java.time.LocalDateTime.now()).toMinutes();
            // 未来时间（客户端时钟偏移）按"刚刚"处理，不能返回负数把优先级算崩
            return m <= 0 ? 0 : (int) (m / 60);
        } catch (Exception e) {
            return 24;
        }
    }

    private static int intOf(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? 0 : Integer.parseInt(String.valueOf(o).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String firstNonNull(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    /** 单台终端的聚合特征 */
    private static class HostAgg {
        final String agentId;
        String hostName;
        String ipAddress;
        String unitLevel1;
        String unitLevel2;
        String unitLevel3;
        String unitLevel4;
        int pendingAlerts;
        String severity;
        int suspiciousFindings;
        /** 计划任务条数：仅用于展示，不计入可疑项（正常机器也有十几条） */
        int scheduledTasks;
        /** 取证数据是否完整。不完整时"没发现可疑"不能当作结论 */
        boolean collectionDegraded;
        /**
         * 是否真的查过取证。
         *
         * <p>这个标记区分两种完全不同的情况：<b>查了但没有报告</b>（遥测缺失，是真风险）
         * 与<b>根本没查</b>（低价值终端，为了省一次调用被跳过）。
         * 不区分的话，所有被跳过的低危终端都会在标题上显示"遥测缺失"，
         * 队列里一半的项都带着这个标签，值班人员很快就会学会无视它——
         * 一个总在喊的警报等于没有警报。
         */
        boolean forensicsChecked;
        String osType;
        int tacticCount;
        boolean hasTelemetry = true;
        /** 距最后一次出现的小时数，初值取大值以便被真实时间覆盖（Math.min） */
        int lastSeenHours = Integer.MAX_VALUE;
        final Map<String, Integer> typeCounts = new LinkedHashMap<>();

        HostAgg(String agentId) {
            this.agentId = agentId;
        }

        int rankSeverity() {
            return rank(severity);
        }
    }
}
