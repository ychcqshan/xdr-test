package com.xdr.insight.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.insight.client.BoardQueryClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 运营分析看板：管理视图 / 运营视图。
 *
 * 与原型 prototype/ops-insight 对齐：两块屏给两类人看同一批数据。
 * 管理视图回答"要不要管、投多少、归谁"，运营视图回答"现在处理哪条、怎么处理"。
 *
 * 三条硬规矩：
 * 1. 每个区块带 dataStatus（ok / empty / gap）。缺数据要写清"缺什么、怎么补"，
 *    不能用 0 冒充"很干净"——这是看板最容易被当场问住的地方。
 * 2. 全部只读，看板自身不写任何数据。
 * 3. 聚合在内存做，单屏跨服务调用控制在 5 次以内（合规按终端遍历是唯一例外，且限 50 台）。
 */
@Slf4j
@Service
public class BoardService {

    private final BoardQueryClient client;
    private final ObjectMapper mapper = new ObjectMapper();

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    public BoardService(BoardQueryClient client) {
        this.client = client;
    }

    // ==================================================================
    // 管理视图
    // ==================================================================

    public Map<String, Object> manage() {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> assets = client.assets();
        Map<String, Object> assetStats = client.assetStats();
        Map<String, Object> alertStats = client.alertStats();
        List<Map<String, Object>> highAlerts = client.alerts("HIGH", null, 200);
        List<Map<String, Object>> critAlerts = client.alerts("CRITICAL", null, 50);

        Map<String, String> nameOf = new LinkedHashMap<>();
        Map<String, String> deptOf = new LinkedHashMap<>();
        for (Map<String, Object> a : assets) {
            String id = str(a.get("agentId"));
            nameOf.put(id, str(a.get("hostname")));
            deptOf.put(id, deptKey(a));
        }

        long total = num(assetStats.get("total"), assets.size());
        long online = num(assetStats.get("online"), countOnline(assets));
        long offline = Math.max(0, total - online);
        long alertTotal = num(alertStats.get("total"), 0);
        long pending = num(alertStats.get("new"), 0);
        long pendingHigh = highAlerts.stream().filter(a -> "NEW".equalsIgnoreCase(str(a.get("status")))).count();
        long pendingCrit = critAlerts.stream().filter(a -> "NEW".equalsIgnoreCase(str(a.get("status")))).count();
        int win7 = countWin7(assets);
        int noDept = countNoDept(assets);
        int breached = distinctAgents(highAlerts, critAlerts);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        out.put("costMs", System.currentTimeMillis() - t0);
        out.put("scope", scopeOf(total, online, alertTotal));
        out.put("verdict", verdict(total, online, offline, pending, pendingHigh, pendingCrit,
                highAlerts.size(), critAlerts.size(), noDept, win7));
        out.put("kpis", kpis(total, online, offline, breached, win7, highAlerts.size(), pending));
        out.put("departments", departments(assets, highAlerts, deptOf));
        out.put("compliance", compliance(assets, nameOf, deptOf));
        out.put("efficiency", efficiency(alertTotal));
        out.put("events", events(highAlerts, critAlerts, nameOf));
        out.put("decisions", decisions(highAlerts, critAlerts, noDept, win7, pending, nameOf));
        return out;
    }

    private Map<String, Object> scopeOf(long total, long online, long alerts) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("assets", total);
        m.put("online", online);
        m.put("offline", Math.max(0, total - online));
        m.put("alerts", alerts);
        return m;
    }

    /** 一句话态势：数字全部现算，不含写死的结论 */
    private Map<String, Object> verdict(long total, long online, long offline, long pending, long pendingHigh,
            long pendingCrit, int highRecent, int critRecent, int noDept, int win7) {
        List<String> parts = new ArrayList<>();
        long onlinePct = Math.round(online * 100.0 / Math.max(1, total));
        parts.add("在管终端 " + total + " 台，在线 " + online + " 台（" + onlinePct + "%）");
        if (pending > 0) {
            StringBuilder sb = new StringBuilder("待处置告警 " + pending + " 条");
            if (pendingCrit > 0) {
                sb.append("，其中严重级 ").append(pendingCrit).append(" 条");
            } else if (pendingHigh > 0) {
                sb.append("，其中高危 ").append(pendingHigh).append(" 条");
            }
            parts.add(sb.toString());
        } else {
            parts.add("暂无待处置告警");
        }
        if (noDept > 0) {
            parts.add(noDept + " 台未登记所属部门，整改无法落到人");
        }
        if (win7 > 0) {
            parts.add(win7 + " 台 Win7 已停止支持，采集覆盖受限");
        }

        String level;
        String title;
        if (pendingCrit > 0) {
            level = "ALERT";
            title = "本周态势：需立即处置";
        } else if (pendingHigh > 0 || noDept > 0) {
            level = "ATTENTION";
            title = "本周态势：需关注";
        } else {
            level = "CALM";
            title = "本周态势：平稳";
        }

        List<Map<String, Object>> sides = new ArrayList<>();
        sides.add(side("待处置", pending + " 条"));
        sides.add(side("高危以上", (pendingHigh + pendingCrit) + " 条"));
        sides.add(side("离线", offline + " 台"));
        sides.add(side("待补录部门", noDept + " 台"));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("title", title);
        m.put("text", String.join("；", parts) + "。");
        m.put("sides", sides);
        m.put("dataStatus", total == 0 ? "empty" : "ok");
        return m;
    }

    private Map<String, Object> side(String label, String value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        return m;
    }

    private List<Map<String, Object>> kpis(long total, long online, long offline, int breached,
            int win7, int highAlerts, long pending) {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(kpi("breach", "失陷风险", breached, "台",
                breached == 0 ? "近期高危告警未涉及在管终端" : "近期出现高危告警的终端数",
                breached > 0 ? "red" : "green", total == 0 ? "empty" : "ok"));
        // 暴露面要按终端统计对外开放的高危端口，asset-service 没有该聚合接口
        list.add(kpi("exposure", "暴露面", null, "台",
                "需按终端端口明细统计，当前无聚合接口", "gray", "gap"));
        list.add(kpi("coverage", "探针覆盖", online + "/" + total, "",
                offline == 0 ? "全部在线" : offline + " 台离线或未启动",
                offline > 0 ? "amber" : "green", total == 0 ? "empty" : "ok"));
        list.add(kpi("win7", "版本风险", win7, "台",
                win7 == 0 ? "无 Win7 终端" : "Win7 已停止支持，USB 与脚本内容无法采集",
                win7 > 0 ? "amber" : "green", "ok"));
        list.add(kpi("backlog", "处置积压", pending, "条",
                highAlerts == 0 ? "无高危待处置" : "高危及以上 " + highAlerts + " 条在队列中",
                pending > 0 ? "amber" : "green", total == 0 ? "empty" : "ok"));
        return list;
    }

    private Map<String, Object> kpi(String key, String label, Object value, String unit, String note,
            String tone, String status) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("value", value);
        m.put("unit", unit);
        m.put("note", note);
        m.put("tone", tone);
        m.put("dataStatus", status);
        return m;
    }

    /**
     * 部门风险排名。
     * 风险分 = 高危以上告警 ×3 + 离线 ×1。未登记部门的终端单独成组，不隐藏。
     */
    private Map<String, Object> departments(List<Map<String, Object>> assets,
            List<Map<String, Object>> highAlerts, Map<String, String> deptOf) {
        Map<String, int[]> agg = new TreeMap<>();
        for (Map<String, Object> a : assets) {
            String key = deptKey(a);
            int[] v = agg.computeIfAbsent(key, k -> new int[3]);
            v[0]++;
            if (!"ONLINE".equalsIgnoreCase(str(a.get("status")))) {
                v[1]++;
            }
            if (!str(a.get("responsiblePerson")).isBlank()) {
                v[2]++;
            }
        }
        Map<String, Integer> deptHigh = new LinkedHashMap<>();
        for (Map<String, Object> al : highAlerts) {
            String d = deptOf.getOrDefault(str(al.get("agentId")), "未登记部门");
            deptHigh.merge(d, 1, Integer::sum);
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        int noDept = 0;
        for (Map.Entry<String, int[]> e : agg.entrySet()) {
            int total = e.getValue()[0];
            int offline = e.getValue()[1];
            int high = deptHigh.getOrDefault(e.getKey(), 0);
            int score = high * 3 + offline;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("department", e.getKey());
            r.put("total", total);
            r.put("high", high);
            r.put("offline", offline);
            r.put("withOwner", e.getValue()[2]);
            r.put("riskScore", score);
            r.put("risk", score >= 9 ? "HIGH" : score >= 3 ? "MEDIUM" : "LOW");
            rows.add(r);
            if ("未登记部门".equals(e.getKey())) {
                noDept = total;
            }
        }
        rows.sort(Comparator.comparingInt(m -> -((int) m.get("riskScore"))));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", rows);
        m.put("noDeptCount", noDept);
        if (rows.isEmpty()) {
            m.put("dataStatus", "empty");
            m.put("gapReason", "资产库暂无终端，无法按部门统计");
        } else if (noDept > 0) {
            m.put("dataStatus", "gap");
            m.put("gapReason", noDept + " 台终端未登记所属部门，已单列为「未登记部门」；补录后排名才完整");
        } else {
            m.put("dataStatus", "ok");
        }
        return m;
    }

    /**
     * 合规达标。compliance-service 只有单机结果接口，按终端遍历（限 50 台）。
     * details 是 JSON 字符串数组，元素含 key/name/status/message，从中取不达标项。
     */
    private Map<String, Object> compliance(List<Map<String, Object>> assets, Map<String, String> nameOf,
            Map<String, String> deptOf) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (assets.size() > 50) {
            m.put("dataStatus", "gap");
            m.put("gapReason", "终端 " + assets.size() + " 台，全量合规需逐机查询；请在合规页按部门分批查看");
            m.put("total", 0);
            m.put("gaps", List.of());
            return m;
        }
        int pass = 0, warn = 0, fail = 0, other = 0;
        int coveredAgents = 0;
        List<Map<String, Object>> gaps = new ArrayList<>();
        java.util.Set<String> seenGaps = new java.util.LinkedHashSet<>();
        for (Map<String, Object> a : assets) {
            String agentId = str(a.get("agentId"));
            List<Map<String, Object>> results = client.complianceResults(agentId);
            if (results.isEmpty()) {
                continue;
            }
            coveredAgents++;
            for (Map<String, Object> r : results) {
                String st = str(r.get("status")).toUpperCase();
                switch (st) {
                    case "PASS" -> pass++;
                    case "WARN", "WARNING" -> warn++;
                    case "FAIL" -> fail++;
                    default -> other++;
                }
                if (gaps.size() < 8 && ("FAIL".equals(st) || "WARNING".equals(st) || "WARN".equals(st))) {
                    for (Map<String, Object> item : parseDetails(str(r.get("details")))) {
                        if (gaps.size() >= 8) {
                            break;
                        }
                        String itemStatus = str(item.get("status")).toUpperCase();
                        if (!"FAIL".equals(itemStatus) && !"WARNING".equals(itemStatus)) {
                            continue;
                        }
                        // 同一检查项在多台终端上重复出现时只留一条，否则列表会被同一条款刷屏
                        String dedupe = str(r.get("standardId")) + "|" + str(item.get("name"))
                                + "|" + str(item.get("message"));
                        if (!seenGaps.add(dedupe)) {
                            continue;
                        }
                        Map<String, Object> g = new LinkedHashMap<>();
                        g.put("standard", str(r.get("standardId")));
                        g.put("item", str(item.get("name")));
                        g.put("itemStatus", itemStatus);
                        g.put("message", str(item.get("message")));
                        g.put("hostname", nameOf.getOrDefault(agentId, agentId));
                        g.put("owner", deptOf.getOrDefault(agentId, "未登记部门"));
                        gaps.add(g);
                    }
                }
            }
        }
        int total = pass + warn + fail + other;
        m.put("total", total);
        m.put("pass", pass);
        m.put("warn", warn);
        m.put("fail", fail);
        m.put("other", other);
        m.put("coveredAgents", coveredAgents);
        m.put("agentTotal", assets.size());
        m.put("gaps", gaps);

        if (total == 0) {
            m.put("dataStatus", "empty");
            m.put("rate", null);
            m.put("gapReason", "尚无合规检查结果（未下发检查策略，或探针未上报）");
        } else if (pass == 0 && fail == 0) {
            // 全是 WARNING 时算达标率只会得到 0%，会被读成"完全不达标"，这里不出数字只说明
            m.put("dataStatus", "ok");
            m.put("rate", null);
            m.put("rateNote", total + " 项检查结果全部为警告（部分符合），既无明确达标也无明确不达标，故不计算达标率");
        } else {
            m.put("dataStatus", "ok");
            m.put("rate", Math.round(pass * 1000.0 / total) / 10.0);
            if (other > 0) {
                m.put("gapReason", other + " 条记录状态既非 PASS/WARN/FAIL，可能仍在检查中");
            }
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseDetails(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            Object o = mapper.readValue(json, Object.class);
            if (o instanceof List<?> l) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object e : l) {
                    if (e instanceof Map<?, ?> mm) {
                        out.add((Map<String, Object>) mm);
                    }
                }
                return out;
            }
        } catch (Exception e) {
            log.debug("合规 details 解析失败：{}", e.getMessage());
        }
        return List.of();
    }

    /**
     * 运营效能。MTTR 用已处置告警的 resolvedAt - createdAt 平均。
     * 当前没有处置记录时这一栏必须是 gap —— 填 0 会被读成"处置零延迟"。
     */
    private Map<String, Object> efficiency(long alertTotal) {
        List<Map<String, Object>> resolved = client.alerts(null, "RESOLVED", 200);
        List<Map<String, Object>> ignored = client.alerts(null, "IGNORED", 200);
        List<Map<String, Object>> items = new ArrayList<>();

        long sumMinutes = 0;
        int counted = 0;
        for (Map<String, Object> a : resolved) {
            LocalDateTime created = parse(str(a.get("createdAt")));
            LocalDateTime done = parse(str(a.get("resolvedAt")));
            if (created != null && done != null && !done.isBefore(created)) {
                sumMinutes += Duration.between(created, done).toMinutes();
                counted++;
            }
        }

        Map<String, Object> mttr = new LinkedHashMap<>();
        mttr.put("key", "mttr");
        mttr.put("label", "平均处置时长 MTTR");
        if (counted == 0) {
            mttr.put("value", null);
            mttr.put("note", "暂无已处置告警，无法计算（处置几条后自动出现）");
            mttr.put("status", "gap");
        } else {
            mttr.put("value", Math.round(sumMinutes / 60.0 / counted * 10) / 10.0);
            mttr.put("unit", "小时");
            mttr.put("note", "基于 " + counted + " 条已处置告警");
            mttr.put("status", "ok");
        }
        items.add(mttr);

        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("key", "falsePositive");
        fp.put("label", "误报标记");
        fp.put("value", ignored.size());
        fp.put("unit", "条");
        fp.put("note", ignored.isEmpty() ? "尚无被标记为忽略的告警" : "已忽略 " + ignored.size() + " 条");
        fp.put("status", ignored.isEmpty() ? "empty" : "ok");
        items.add(fp);

        Map<String, Object> closed = new LinkedHashMap<>();
        closed.put("key", "closed");
        closed.put("label", "已闭环告警");
        closed.put("value", resolved.size());
        closed.put("unit", "条");
        closed.put("note", resolved.isEmpty() ? "还没有处置完成的告警" : "含人工处置与自动闭环");
        closed.put("status", resolved.isEmpty() ? "empty" : "ok");
        items.add(closed);

        Map<String, Object> ratio = new LinkedHashMap<>();
        ratio.put("key", "closureRate");
        ratio.put("label", "闭环率");
        long doneAll = resolved.size() + ignored.size();
        if (alertTotal == 0) {
            ratio.put("value", null);
            ratio.put("note", "暂无告警");
            ratio.put("status", "empty");
        } else {
            ratio.put("value", Math.round(doneAll * 1000.0 / alertTotal) / 10.0);
            ratio.put("unit", "%");
            ratio.put("note", "已处理 " + doneAll + " / 累计 " + alertTotal + " 条");
            ratio.put("status", "ok");
        }
        items.add(ratio);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("dataStatus", counted == 0 ? "gap" : "ok");
        return m;
    }

    /** 重点事件：最近的高危/严重告警，按时间倒序取 6 条 */
    private Map<String, Object> events(List<Map<String, Object>> high, List<Map<String, Object>> crit,
            Map<String, String> nameOf) {
        List<Map<String, Object>> all = new ArrayList<>();
        all.addAll(crit);
        all.addAll(high);
        all.sort(Comparator.comparing((Map<String, Object> a) -> str(a.get("createdAt"))).reversed());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> a : all) {
            if (rows.size() >= 6) {
                break;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("time", formatTime(str(a.get("createdAt"))));
            r.put("level", str(a.get("level")));
            r.put("title", str(a.get("title")));
            r.put("hostname", nameOf.getOrDefault(str(a.get("agentId")), str(a.get("agentId"))));
            r.put("agentId", str(a.get("agentId")));
            r.put("state", stateOf(str(a.get("status"))));
            rows.add(r);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", rows);
        m.put("dataStatus", rows.isEmpty() ? "empty" : "ok");
        if (rows.isEmpty()) {
            m.put("gapReason", "近 200 条告警中没有 HIGH/CRITICAL 级别记录");
        }
        return m;
    }

    /** 待决策事项：只表达"需要拍什么板"，不给结论、不代替人工审批 */
    private Map<String, Object> decisions(List<Map<String, Object>> high, List<Map<String, Object>> crit,
            int noDept, int win7, long pending, Map<String, String> nameOf) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (!crit.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("title", "处置严重级告警 " + crit.size() + " 条");
            r.put("tag", "待决策");
            r.put("tone", "red");
            r.put("detail", "涉及 " + distinctAgents(crit, List.of()) + " 台终端，建议先取证再隔离");
            r.put("actions", List.of("查看告警", "进入运营视图"));
            rows.add(r);
        }
        if (!high.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("title", "安排处置高危告警 " + high.size() + " 条");
            r.put("tag", "需安排");
            r.put("tone", "amber");
            r.put("detail", "待处置 " + pending + " 条，建议按终端聚类后批量复核");
            r.put("actions", List.of("进入运营视图"));
            rows.add(r);
        }
        if (noDept > 0) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("title", "补录 " + noDept + " 台终端的归属部门");
            r.put("tag", "需协调");
            r.put("tone", "amber");
            r.put("detail", "部门为空时整改无法落到责任人，部门排名也不完整");
            r.put("actions", List.of("前往资产页"));
            rows.add(r);
        }
        if (win7 > 0) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("title", "评估 " + win7 + " 台 Win7 终端迁移");
            r.put("tag", "需资源");
            r.put("tone", "amber");
            r.put("detail", "Win7 已停止支持，USB 接入与脚本内容无法采集，痕迹排查存在盲区");
            r.put("actions", List.of("查看清单"));
            rows.add(r);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", rows);
        m.put("dataStatus", rows.isEmpty() ? "empty" : "ok");
        if (rows.isEmpty()) {
            m.put("gapReason", "当前没有需要上报决策的事项");
        }
        return m;
    }

    // ==================================================================
    // 运营视图
    // ==================================================================

    public Map<String, Object> ops() {
        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> newAlerts = client.alerts(null, "NEW", 100);
        Map<String, Object> alertStats = client.alertStats();
        Map<String, String> nameOf = new LinkedHashMap<>();
        for (Map<String, Object> a : client.assets()) {
            nameOf.put(str(a.get("agentId")), str(a.get("hostname")));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        out.put("shift", shift(alertStats, newAlerts));
        out.put("queue", queue(newAlerts, nameOf));
        out.put("workbench", workbench(newAlerts, nameOf));
        out.put("falsePositive", falsePositive());
        out.put("handover", handover(alertStats, newAlerts));
        out.put("costMs", System.currentTimeMillis() - t0);
        return out;
    }

    /** 班次：白班 08:00-20:00，夜班 20:00-08:00；进度 = 已过时长 / 12 小时 */
    private Map<String, Object> shift(Map<String, Object> alertStats, List<Map<String, Object>> newAlerts) {
        LocalTime now = LocalTime.now();
        boolean day = now.getHour() >= 8 && now.getHour() < 20;
        long elapsed;
        if (day) {
            elapsed = Duration.between(LocalTime.of(8, 0), now).toMinutes();
        } else if (now.getHour() >= 20) {
            elapsed = Duration.between(LocalTime.of(20, 0), now).toMinutes();
        } else {
            elapsed = Duration.between(LocalTime.of(20, 0), LocalTime.of(23, 59, 59)).toMinutes()
                    + Duration.between(LocalTime.MIN, now).toMinutes() + 1;
        }
        elapsed = Math.max(0, Math.min(720, elapsed));
        int progress = (int) Math.round(elapsed * 100.0 / 720);

        long p0 = newAlerts.stream().filter(a -> "CRITICAL".equalsIgnoreCase(str(a.get("level")))).count();
        long p1 = newAlerts.stream().filter(a -> "HIGH".equalsIgnoreCase(str(a.get("level")))).count();

        List<Map<String, Object>> stats = new ArrayList<>();
        stats.add(stat("P0 待办", String.valueOf(p0), p0 > 0 ? "red" : "green"));
        stats.add(stat("P1 待办", String.valueOf(p1), p1 > 0 ? "amber" : "green"));
        stats.add(stat("待处置合计", String.valueOf(num(alertStats.get("new"), 0)), "amber"));
        stats.add(stat("累计告警", String.valueOf(num(alertStats.get("total"), 0)), "gray"));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", day ? "白班 08:00 - 20:00" : "夜班 20:00 - 08:00");
        m.put("progress", progress);
        m.put("elapsedMinutes", elapsed);
        m.put("remainMinutes", 720 - elapsed);
        m.put("stats", stats);
        m.put("dataStatus", "ok");
        return m;
    }

    private Map<String, Object> stat(String label, String value, String tone) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        m.put("tone", tone);
        return m;
    }

    /** 今日待办：未处置告警按 CRITICAL > HIGH > MEDIUM > LOW 排，同级按时间倒序 */
    private Map<String, Object> queue(List<Map<String, Object>> newAlerts, Map<String, String> nameOf) {
        List<Map<String, Object>> sorted = new ArrayList<>(newAlerts);
        sorted.sort(Comparator
                .comparingInt((Map<String, Object> a) -> levelWeight(str(a.get("level"))))
                .thenComparing(a -> str(a.get("createdAt")), Comparator.reverseOrder()));

        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> a : sorted) {
            if (rows.size() >= 12) {
                break;
            }
            String agentId = str(a.get("agentId"));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("priority", priorityOf(str(a.get("level"))));
            r.put("level", str(a.get("level")));
            r.put("hostname", nameOf.getOrDefault(agentId, agentId));
            r.put("agentId", agentId);
            r.put("title", str(a.get("title")));
            r.put("threatType", str(a.get("threatType")));
            r.put("time", formatTime(str(a.get("createdAt"))));
            r.put("status", str(a.get("status")));
            r.put("alertId", str(a.get("id")));
            rows.add(r);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", rows);
        m.put("total", newAlerts.size());
        m.put("dataStatus", rows.isEmpty() ? "empty" : "ok");
        if (rows.isEmpty()) {
            m.put("gapReason", "当前没有待处置告警");
        }
        return m;
    }

    /** 处置工作台：聚焦队列首条告警对应的终端 */
    private Map<String, Object> workbench(List<Map<String, Object>> newAlerts, Map<String, String> nameOf) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (newAlerts.isEmpty()) {
            m.put("dataStatus", "empty");
            m.put("gapReason", "没有待处置告警，工作台暂无可聚焦对象");
            return m;
        }
        List<Map<String, Object>> sorted = new ArrayList<>(newAlerts);
        sorted.sort(Comparator.comparingInt((Map<String, Object> a) -> levelWeight(str(a.get("level")))));
        String agentId = str(sorted.get(0).get("agentId"));
        Map<String, Object> summary = client.assetSummary(agentId);
        if (summary == null) {
            m.put("dataStatus", "gap");
            m.put("agentId", agentId);
            m.put("hostname", nameOf.getOrDefault(agentId, agentId));
            m.put("gapReason", "该终端不在资产库（可能已下线或未上报属性）");
            return m;
        }
        List<Map<String, Object>> recent = new ArrayList<>();
        for (Map<String, Object> a : sorted) {
            if (!agentId.equals(str(a.get("agentId")))) {
                continue;
            }
            if (recent.size() >= 4) {
                break;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("title", str(a.get("title")));
            r.put("level", str(a.get("level")));
            r.put("time", formatTime(str(a.get("createdAt"))));
            recent.add(r);
        }
        m.put("dataStatus", "ok");
        m.put("agentId", agentId);
        m.put("hostname", str(summary.get("hostname")));
        m.put("ip", str(summary.get("ipAddress")));
        m.put("osType", str(summary.get("osType")));
        m.put("osVersion", str(summary.get("osVersion")));
        m.put("status", str(summary.get("status")));
        m.put("department", normalizeDept(str(summary.get("department"))));
        m.put("counts", summary.get("counts"));
        m.put("recentAlerts", recent);
        return m;
    }

    /** 误报治理：按威胁类型看告警分布 + 已忽略数（告警表没有独立误报标记，如实说明） */
    private Map<String, Object> falsePositive() {
        List<Map<String, Object>> ignored = client.alerts(null, "IGNORED", 200);
        List<Map<String, Object>> all = client.alerts(null, null, 200);
        Map<String, int[]> byType = new LinkedHashMap<>();
        for (Map<String, Object> a : all) {
            String t = str(a.get("threatType"));
            byType.computeIfAbsent(t.isBlank() ? "UNKNOWN" : t, k -> new int[2])[0]++;
        }
        for (Map<String, Object> a : ignored) {
            String t = str(a.get("threatType"));
            byType.computeIfAbsent(t.isBlank() ? "UNKNOWN" : t, k -> new int[2])[1]++;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        byType.entrySet().stream()
                .sorted((x, y) -> Integer.compare(y.getValue()[0], x.getValue()[0]))
                .limit(8)
                .forEach(e -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("type", e.getKey());
                    r.put("count", e.getValue()[0]);
                    r.put("ignored", e.getValue()[1]);
                    r.put("verdict", e.getValue()[1] > 0 ? "存在忽略记录" : "待人工判断");
                    rows.add(r);
                });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", rows);
        m.put("ignoredCount", ignored.size());
        m.put("dataStatus", rows.isEmpty() ? "empty" : "ok");
        m.put("gapReason", "告警表没有独立的误报标记字段，这里按「已忽略」近似统计；"
                + "要统计真实误报率需要在处置时勾选误报原因");
        return m;
    }

    /** 值班交接：把未闭环的高危告警压成几条交接事项，交接说明不代填 */
    private Map<String, Object> handover(Map<String, Object> alertStats, List<Map<String, Object>> newAlerts) {
        long total = num(alertStats.get("total"), 0);
        long pending = num(alertStats.get("new"), 0);
        long highPending = newAlerts.stream().filter(a -> "HIGH".equalsIgnoreCase(str(a.get("level")))).count();
        long critPending = newAlerts.stream().filter(a -> "CRITICAL".equalsIgnoreCase(str(a.get("level")))).count();

        List<Map<String, Object>> items = new ArrayList<>();
        items.add(handoverItem("待处置告警", pending + " 条", pending > 0 ? "下个班次需继续跟进" : "已清空"));
        items.add(handoverItem("其中高危及以上", (highPending + critPending) + " 条",
                (highPending + critPending) > 0 ? "优先级高于新告警" : "无"));
        items.add(handoverItem("累计告警", total + " 条", "含历史已处置记录"));
        items.add(handoverItem("交接说明", pending > 0 ? "需人工补充" : "无待交接事项",
                pending > 0 ? "系统不代填交接内容，避免交接记录失真" : ""));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("dataStatus", "ok");
        return m;
    }

    private Map<String, Object> handoverItem(String label, String value, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("value", value);
        m.put("note", note);
        return m;
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private static int levelWeight(String level) {
        return switch (level.toUpperCase()) {
            case "CRITICAL" -> 0;
            case "HIGH" -> 1;
            case "MEDIUM" -> 2;
            case "LOW" -> 3;
            default -> 4;
        };
    }

    private static String priorityOf(String level) {
        return switch (level.toUpperCase()) {
            case "CRITICAL" -> "P0";
            case "HIGH" -> "P1";
            case "MEDIUM" -> "P2";
            default -> "P3";
        };
    }

    private static String stateOf(String status) {
        return switch (status.toUpperCase()) {
            case "NEW" -> "待处置";
            case "RESOLVED" -> "已闭环";
            case "IGNORED" -> "已忽略";
            case "PROCESSING", "IN_PROGRESS" -> "处置中";
            default -> status;
        };
    }

    private static int countOnline(List<Map<String, Object>> assets) {
        int n = 0;
        for (Map<String, Object> a : assets) {
            if ("ONLINE".equalsIgnoreCase(str(a.get("status")))) {
                n++;
            }
        }
        return n;
    }

    private static int countWin7(List<Map<String, Object>> assets) {
        int n = 0;
        for (Map<String, Object> a : assets) {
            if (str(a.get("osVersion")).startsWith("6.1")) {
                n++;
            }
        }
        return n;
    }

    private static int countNoDept(List<Map<String, Object>> assets) {
        int n = 0;
        for (Map<String, Object> a : assets) {
            if ("未登记部门".equals(deptKey(a))) {
                n++;
            }
        }
        return n;
    }

    /**
     * 部门占位值统一归到「未登记部门」。
     * 资产台账里会出现 "-"、"无" 这类占位写法，不归一的话排名里会冒出一行叫 "-" 的部门。
     */
    private static final java.util.Set<String> DEPT_PLACEHOLDERS = java.util.Set.of(
            "-", "—", "——", "/", "无", "未登记", "未知", "不祥", "不详");

    private static String deptKey(Map<String, Object> asset) {
        return normalizeDept(str(asset.get("department")));
    }

    private static String normalizeDept(String d) {
        String v = d == null ? "" : d.trim();
        if (v.isEmpty() || DEPT_PLACEHOLDERS.contains(v)) {
            return "未登记部门";
        }
        return v;
    }

    private static int distinctAgents(List<Map<String, Object>> a1, List<Map<String, Object>> a2) {
        java.util.Set<String> s = new java.util.LinkedHashSet<>();
        for (Map<String, Object> a : a1) {
            s.add(str(a.get("agentId")));
        }
        for (Map<String, Object> a : a2) {
            s.add(str(a.get("agentId")));
        }
        return s.size();
    }

    private static String formatTime(String iso) {
        LocalDateTime t = parse(iso);
        return t == null ? iso : t.format(TIME_FMT);
    }

    private static LocalDateTime parse(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(iso.length() > 19 ? iso.substring(0, 19) : iso);
        } catch (Exception e) {
            return null;
        }
    }

    private static long num(Object o, long dft) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return o == null ? dft : Long.parseLong(o.toString());
        } catch (NumberFormatException e) {
            return dft;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
