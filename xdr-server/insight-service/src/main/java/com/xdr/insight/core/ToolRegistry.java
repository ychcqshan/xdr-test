package com.xdr.insight.core;

import com.xdr.insight.client.InsightQueryClient;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 取数工具白名单。
 * <p>
 * 这里不做"什么都能查"的通用查询：每个工具对应一条已存在的只读接口，参数是固定枚举或数字，
 * 不拼 SQL、不收自由文本做过滤条件。模型能决定的只有「查哪个、查几次、看多少条」，
 * 不能决定「查哪张表」。
 * <p>
 * 工具描述是这套机制里最需要认真写的一段：模型选错工具，后面分析得再漂亮也是错的。
 * 所以每条描述都写清「什么时候用」和「取不到时改用什么」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ToolRegistry {

    private final InsightQueryClient query;

    private final Map<String, InsightTool> tools = new LinkedHashMap<>();

    @PostConstruct
    void init() {
        // ---------- 资产面 ----------
        add(new InsightTool("asset.search", Catalog.SK_ASSET_DETAIL, "检索终端",
                "按主机名、IP 或 agentId 模糊检索终端，返回 agentId 与在线状态。"
                        + "当用户用主机名/IP 指代某台机器、而当前没有绑定终端时，先用它把机器找出来。",
                schema(props(
                        "keyword", param("string", "主机名 / IP / agentId 片段，可空（空则返回前若干台）"),
                        "size", param("integer", "返回条数，默认 10，最多 20")), List.of()),
                (args, bound) -> query.assetSearch(str(args.get("keyword")), integer(args.get("size"), 10))));

        add(new InsightTool("asset.stats", Catalog.SK_ASSET_STATS, "资产总览",
                "全网终端总数、在线与离线数量。用于回答「资产规模」「在线率」这类全局问题。",
                schema(props(), List.of()),
                (args, bound) -> query.assetStatsSimple()));

        add(new InsightTool("asset.profile", Catalog.SK_ASSET_DETAIL, "终端画像",
                "指定终端的属性与各类资产数量：主机名、系统版本、IP、在线状态、进程数、端口数、软件数。"
                        + "回答「这台机器什么情况」的第一步，先拿画像再决定看哪类明细。",
                schema(agentIdProps(), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.asset.profile");
                    }
                    return query.assetDetail(id);
                }));

        add(new InsightTool("asset.inventory", Catalog.SK_ASSET_DETAIL, "资产明细清单",
                "取指定终端某一类资产的明细。type 取值：PROCESS（进程，含命令行与可执行路径）、"
                        + "NETWORK（端口与外联，含远端地址与进程名）、SOFTWARE（已装软件及版本）、"
                        + "USB（外设接入记录）、LOGIN（登录记录）、SCHEDULED_TASK（计划任务，"
                        + "注意：多数终端未上报该类，查计划任务请优先用 asset.forensics 的取证快照）。",
                schema(props(
                        "agentId", agentIdParam(),
                        "type", enumParam("资产类型", List.of("PROCESS", "NETWORK", "SOFTWARE", "USB",
                                "LOGIN", "SCHEDULED_TASK")),
                        "limit", param("integer", "返回条数，默认 30，最多 80")), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.asset.inventory");
                    }
                    return query.assetInventory(id, str(args.get("type"), "PROCESS"),
                            integer(args.get("limit"), 30));
                }));

        add(new InsightTool("asset.events", Catalog.SK_ASSET_DETAIL, "网络与登录事件",
                "取指定终端的事件型数据（带时间戳、可看趋势）：DNS（域名解析记录，查 C2 外联线索）、"
                        + "TRAFFIC（网络流，含源/目的 IP、端口与次数）、LOGIN（登录事件）、USB（外设事件）。"
                        + "返回里 topPeers/topDomains 是按对端与域名聚合的去重统计（hits 为次数、"
                        + "batches 为出现在几个采集批次，>1 说明反复发生），suspectDomains/nonStandardPeers "
                        + "是代码判定的形态特征（随机串域名、公网非标准端口），samples 只是抽样明细。"
                        + "要判断「有没有外联可疑域名」或「什么时候连过哪里」，用这个而不是 port 清单。",
                schema(props(
                        "agentId", agentIdParam(),
                        "type", enumParam("事件类型", List.of("DNS", "TRAFFIC", "LOGIN", "USB")),
                        "limit", param("integer", "抽样条数，默认 50，最多 80（聚合统计基于这些抽样）")), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.asset.events");
                    }
                    return query.assetEvents(id, str(args.get("type"), "DNS"), integer(args.get("limit"), 50));
                }));

        add(new InsightTool("asset.timeline", Catalog.SK_ASSET_DETAIL, "变更与快照时间线",
                "取指定终端各采集维度的历史版本时间（进程/端口/软件等在什么时间被更新过）。"
                        + "用于回答「这台机器最近有没有变化」以及变更与告警是否同期。",
                schema(agentIdProps(), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.asset.timeline");
                    }
                    return query.assetTimeline(id);
                }));

        add(new InsightTool("asset.beacon", Catalog.SK_ASSET_DETAIL, "周期外联分析",
                "按采集批次统计指定终端的外联对端：每个对端出现在几个批次（batches）、"
                        + "占全部批次的覆盖率、端口是否固定、每次连接数的波动范围。"
                        + "这是判断「有没有 C2 心跳 / 固定周期外联」的唯一可靠依据 —— "
                        + "asset.events 的明细抽样全在同一个批次里，看不出周期。"
                        + "用户问心跳、守卫、定时回连、外联规律时优先用这个。",
                schema(props(
                        "agentId", agentIdParam(),
                        "hours", param("integer", "回溯小时数，默认 12，最多 72（越大越慢，先用 12，不够再放大）"),
                        "minBatches", param("integer", "只返回出现在至少几个批次的对端，默认 3")), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.asset.beacon");
                    }
                    return query.trafficPeers(id, integer(args.get("hours"), 12),
                            integer(args.get("minBatches"), 3));
                }));

        add(new InsightTool("asset.forensics", Catalog.SK_ASSET_DETAIL, "深度取证报告",
                "取指定终端的入侵痕迹排查报告：计划任务、注册表自启项、WMI 订阅、伪装进程、可疑外联、"
                        + "落地文件残留，均由终端侧实际扫描得到。这是目前唯一能拿到「计划任务」的数据源。"
                        + "用户问计划任务、自启动项、持久化手法时优先用它。",
                schema(agentIdProps(), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.asset.forensics");
                    }
                    return query.assetForensics(id);
                }));

        // ---------- 告警面 ----------
        add(new InsightTool("alert.stats", Catalog.SK_ALERT_STATS, "告警统计",
                "全网告警累计与待处置数量。用于全局态势，不针对某台终端。",
                schema(props(), List.of()),
                (args, bound) -> query.alertStats()));

        add(new InsightTool("alert.search", Catalog.SK_ALERT_RECENT, "检索告警",
                "按终端、等级、状态检索告警明细。要判断某台机器是否失陷，必须带 agentId 查，"
                        + "否则拿到的是全网告警 —— 把全网数字当成某台机器的数字是最常见的误判。",
                schema(props(
                        "agentId", agentIdParam(),
                        "level", enumParam("告警等级（可空）", List.of("CRITICAL", "HIGH", "MEDIUM", "LOW")),
                        "status", enumParam("处置状态（可空）", List.of("NEW", "PROCESSING", "RESOLVED", "IGNORED")),
                        "size", param("integer", "返回条数，默认 20，最多 50")), List.of()),
                (args, bound) -> {
                    String id = str(args.get("agentId"));
                    if (id.isBlank() && bound != null && bound.isAgent()) {
                        id = bound.id();
                    }
                    return query.alertPage(id, str(args.get("level")), str(args.get("status")),
                            integer(args.get("size"), 20));
                }));

        add(new InsightTool("alert.detail", Catalog.SK_ALERT_RECENT, "告警详情",
                "按告警 id 取完整详情：描述、判定依据、证据字段（命令行、进程、外联 IP、哈希等）。"
                        + "要解释「这条告警为什么判成 P0」，必须取详情，不能只看列表标题。",
                schema(props("alertId", param("string", "告警 id，可从 alert.search 的结果里取")),
                        List.of("alertId")),
                (args, bound) -> {
                    String id = str(args.get("alertId"));
                    if (id.isBlank()) {
                        return QueryResult.failed("t.alert.detail", "insight", 0, "缺少 alertId");
                    }
                    return query.alertDetail(id);
                }));

        // ---------- 基线 / 合规 / 策略 ----------
        add(new InsightTool("baseline.diff", Catalog.SK_BASELINE_STATS, "基线偏差",
                "指定终端相对学习期基线的偏差数量与版本。回答「这台机器有没有被改过」用它；"
                        + "偏差本身不等于入侵，要结合变更时间窗判断。",
                schema(agentIdProps(), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.baseline.diff");
                    }
                    return query.baselineStats(id);
                }));

        add(new InsightTool("compliance.result", Catalog.SK_COMPLIANCE_RESULT, "合规检查结果",
                "指定终端的等保检查项结果（达标/不达标清单）。回答「缺哪些合规项」用它。",
                schema(agentIdProps(), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.compliance.result");
                    }
                    return query.complianceResult(id);
                }));

        add(new InsightTool("policy.effective", Catalog.SK_POLICY_EFFECTIVE, "生效策略",
                "指定终端当前实际生效的防护策略与版本。回答「策略配了但没生效」用它。",
                schema(agentIdProps(), List.of()),
                (args, bound) -> {
                    String id = agentId(args, bound);
                    if (id == null) {
                        return needAgent("t.policy.effective");
                    }
                    return query.effectivePolicy(id);
                }));

        log.info("智能问答工具集已注册 {} 个：{}", tools.size(), tools.keySet());
    }

    /**
     * 某个角色当前可用的工具：角色声明的 Skill ∩ 用户没关掉的 Skill。
     * 两边都不满足的不给模型 —— 让模型看得见却调不动，比看不见更糟。
     */
    public List<InsightTool> availableFor(AgentRole role, List<String> enabledSkills) {
        List<InsightTool> out = new ArrayList<>();
        for (InsightTool t : tools.values()) {
            if (role.getSkills() != null && !role.getSkills().contains(t.skill())) {
                continue;
            }
            if (enabledSkills != null && !enabledSkills.contains(t.skill())) {
                continue;
            }
            out.add(t);
        }
        return out;
    }

    public InsightTool find(String name) {
        return tools.get(name);
    }

    public List<InsightTool> all() {
        return new ArrayList<>(tools.values());
    }

    // ---------------- 构造辅助 ----------------

    private void add(InsightTool tool) {
        tools.put(tool.name(), tool);
    }

    private static QueryResult needAgent(String ref) {
        return QueryResult.failed(ref, "insight", 0,
                "没有指定终端：请先用 asset.search 检索，或在会话里绑定一台终端");
    }

    private static String agentId(Map<String, Object> args, Bound bound) {
        String id = str(args.get("agentId"));
        if (id.isBlank() && bound != null && bound.isAgent()) {
            return bound.id();
        }
        return id.isBlank() ? null : id;
    }

    private static Map<String, Object> agentIdProps() {
        return props("agentId", agentIdParam());
    }

    private static Map<String, Object> agentIdParam() {
        return param("string", "终端 agentId。用户已绑定终端时可省略；否则先用 asset.search 查出来");
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (!required.isEmpty()) {
            s.put("required", required);
        }
        return s;
    }

    /** 成对的属性表：key1, schema1, key2, schema2 … */
    private static Map<String, Object> props(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            m.put(String.valueOf(pairs[i]), pairs[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> param(String type, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        return m;
    }

    private static Map<String, Object> enumParam(String desc, List<String> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "string");
        m.put("description", desc);
        m.put("enum", values);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String str(Object o, String dft) {
        String s = str(o);
        return s.isBlank() ? dft : s;
    }

    private static int integer(Object o, int dft) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? dft : Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return dft;
        }
    }
}
