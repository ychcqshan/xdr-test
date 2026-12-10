package com.xdr.insight.core;

import com.xdr.insight.client.InsightQueryClient;
import com.xdr.insight.dto.AnswerStep;
import com.xdr.insight.dto.Evidence;
import com.xdr.insight.dto.InsightAction;
import com.xdr.insight.dto.InsightAnswer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 回答引擎：意图 → 角色 → 查询计划 → 取数 → 装配。
 * <p>
 * 全链路确定性代码，没有一步依赖大模型。模型以后只接管"措辞"，
 * 所以即使模型完全不可用，结论、依据、动作三段仍然齐全 —— 降级是体验降级，不是能力降级。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerEngine {

    private final InsightQueryClient query;

    public InsightAnswer answer(String question, AgentRole role, Bound bound) {
        long t0 = System.currentTimeMillis();
        InsightAnswer ans = new InsightAnswer();
        ans.setAgentRole(role.getId());
        ans.setMode("rule");

        Intent.Result ir = Intent.detect(question);
        ans.setIntent(ir.intent());

        Collector c = new Collector();
        String body;
        String conclusion;
        int confidence;

        switch (ir.intent()) {
            case Intent.INTRUSION -> {
                body = intrusionBody(question, role, bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 60, true);
                if ("response".equals(role.getId())) {
                    // 处置角色不重新判定失陷，只编顺序（角色边界）
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "ISOLATE",
                            "隔离该终端（待确认）", "高",
                            "会中断该终端所有网络业务，含正在运行的生产任务；隔离前须完成内存与进程快照",
                            true));
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "FORENSICS",
                            "下发取证任务（待确认）", "低",
                            "只读取证，不影响业务；取证包落在服务端 evidence 目录", true));
                } else {
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "FORENSICS",
                            "下发取证任务（待确认）", "低",
                            "只读取证，不影响业务；取证包落在服务端 evidence 目录", true));
                }
            }
            case Intent.RESPONSE -> {
                body = responseBody(bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 65, true);
                ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "FORENSICS",
                        "先取证再隔离（推荐顺序）", "低",
                        "取证约 30–90 秒；取证完成后隔离不影响证据完整性", true));
                ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "ISOLATE",
                        "隔离该终端（待确认）", "高",
                        "会中断该终端所有网络业务，需业务方确认时间窗口", true));
            }
            case Intent.BASELINE -> {
                body = baselineBody(bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 65, true);
                ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "REBASELINE",
                        "重新学习该终端基线（待确认）", "中",
                        "会以当前状态为新基线，期间产生的真实篡改将被视为正常，建议先核对偏差明细", true));
            }
            case Intent.COMPLIANCE -> {
                body = complianceBody(bound, role, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 60, true);
                ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "REPORT",
                        "生成整改清单（待确认）", "低",
                        "只导出清单，不改动任何终端配置", true));
            }
            case Intent.POLICY -> {
                body = policyBody(bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 65, true);
            }
            case Intent.ASSET -> {
                body = assetBody(bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 70, false);
            }
            default -> {
                body = overviewBody(bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 55, false);
            }
        }

        if (!"ok".equals(c.worstStatus()) && confidence > 80) {
            confidence = 80;
        }
        ans.setConclusion(conclusion);
        ans.setConfidence(Math.min(confidence, 95));
        ans.setBody(body);
        ans.setEvidence(c.evidence);
        ans.setSteps(c.steps);
        ans.setDurationMs(System.currentTimeMillis() - t0);
        return ans;
    }

    // ==================== 各意图的查询计划与正文 ====================

    private String intrusionBody(String question, AgentRole role, Bound bound, Collector c) {
        StringBuilder b = new StringBuilder();
        b.append("我按「终端属性 → 告警明细 → 基线偏差」三条线核对，只调只读查询，不做任何推测性补全。\n\n");

        QueryResult alert = c.run("取告警统计与近期明细", "近期告警", "alerts", () -> query.alertStats());
        QueryResult recent = c.run("取该终端近期告警明细", "告警明细", "alerts",
                () -> query.recentAlerts(bound.isAgent() ? bound.id() : null, null, 8));

        QueryResult asset = null;
        QueryResult baseline = null;
        if (bound.isAgent()) {
            asset = c.run("取终端属性与进程端口", "终端属性", "assets/" + bound.id(),
                    () -> query.assetDetail(bound.id()));
            baseline = c.run("取该终端基线偏差", "基线偏差", "baselines",
                    () -> query.baselineStats(bound.id()));
        } else {
            c.skipped("单机取证链", "q.asset.detail");
        }

        b.append("**关键发现**\n");
        b.append("1. 告警面（全网口径）：").append(alert.getSummary()).append("\n");
        if (bound.isAgent()) {
            b.append("   该终端近期明细：").append(recent.getHits() > 0 ? topAlertLines(recent) : "无")
                    .append("\n");
        } else if (recent.usable() && recent.getHits() > 0) {
            b.append("   全网近期明细：").append(topAlertLines(recent)).append("\n");
        }
        if (bound.isAgent()) {
            b.append("2. 终端面：").append(asset.getSummary()).append("\n");
            b.append("3. 基线面：").append(baseline.getSummary()).append("\n");
        } else {
            b.append("2. 终端面：**本轮未绑定具体终端**，无法出具单机失陷结论。");
            b.append("绑定终端后我会取该机的完整进程、端口、软件与基线偏差再判。\n");
        }

        b.append("\n**判断**\n");
        long critical = countAlertsByLevel(recent, "CRITICAL") + countAlertsByLevel(recent, "P0");
        long high = countAlertsByLevel(recent, "HIGH") + countAlertsByLevel(recent, "P1");
        if (!bound.isAgent()) {
            b.append("当前结论只覆盖全网告警面，**不足以判定某一台终端是否失陷**。");
            c.setConclusion("全网告警 " + alert.getHits() + " 条，但因未绑定终端，不能出具单机失陷结论");
        } else if (critical > 0) {
            b.append("取到的近期告警中有 ").append(critical).append(" 条严重级，需按证据链逐条确认：");
            b.append("先看命令行是否构成完整攻击链，再看外联 IP 是否与告警情报一致，最后看基线偏差是否同期出现。");
            c.setConclusion("该终端存在 " + critical + " 条严重级告警，倾向「疑似失陷，待证据链确认」");
        } else if (high > 0) {
            b.append("近期有 ").append(high).append(" 条高危但无严重级告警，倾向「可疑但未确认」，");
            b.append("建议先排除误报（白名单、运维窗口）再定级。");
            c.setConclusion("该终端有 " + high + " 条高危告警，暂无严重级，倾向「可疑待确认」");
        } else if (baseline != null && baseline.getHits() > 0) {
            b.append("近期无高危告警，但基线有 ").append(baseline.getHits())
                    .append(" 条偏差。偏差本身不等于入侵，需先确认是否处于合法变更窗口。");
            c.setConclusion("无高危告警，但有 " + baseline.getHits() + " 条基线偏差，倾向「变更待确认」");
        } else {
            b.append("当前可见数据未发现失陷迹象。**但这个结论受采集完整度约束**：");
            b.append("若终端为 Win7 或未开审核策略，部分手法本就采不到，不能等同「干净」。");
            c.setConclusion("当前可见数据未发现失陷迹象，结论受采集完整度约束");
        }

        b.append("\n**执行过程**\n");
        b.append("意图判定：命中关键词「").append(Intent.detect(question).keyword() == null ? "—"
                : Intent.detect(question).keyword()).append("」→ INTRUSION；");
        b.append("角色：").append(role.getName()).append("（").append(role.getScope()).append("）。\n");
        b.append("\n以上数据均来自现网服务实时查询，未使用缓存或推测值。");
        return b.toString();
    }

    private String responseBody(Bound bound, Collector c) {
        StringBuilder b = new StringBuilder();
        b.append("处置顺序按「先留存证据、再阻断、最后清理」编排。顺序颠倒会导致证据被自己破坏。\n\n");

        if (bound.isAgent()) {
            QueryResult asset = c.run("取终端属性确认业务归属", "终端属性", "assets/" + bound.id(),
                    () -> query.assetDetail(bound.id()));
            QueryResult policy = c.run("取该终端生效策略", "生效策略", "policy",
                    () -> query.effectivePolicy(bound.id()));
            b.append("**前置条件**\n");
            b.append("- 目标终端：").append(bound.display()).append("\n");
            b.append("- 终端属性：").append(asset.getSummary()).append("\n");
            b.append("- 生效策略：").append(policy.getSummary()).append("\n");
            c.setConclusion("建议按「取证 → 隔离 → 清理 → 复核」四步执行，每步都可回滚");
        } else {
            c.skipped("终端属性", "q.asset.detail");
            c.setConclusion("未绑定终端，只能给出通用处置顺序；绑定后可给出该机的业务影响面");
        }

        b.append("\n**步骤与回滚**\n");
        b.append("1. **取证**（不可跳过）：拉取进程树、命令行、网络连接、近期登录与基线快照。");
        b.append("回滚方式：只读操作，无需回滚。耗时约 30–90 秒。\n");
        b.append("2. **隔离**：先断外联、保留管理通道，不要直接关机——关机丢内存证据。");
        b.append("回滚方式：解除隔离策略即可恢复，通常在 1 分钟内生效。\n");
        b.append("3. **清理**：按取证结论定点清除持久化项（服务、计划任务、Run 键、WMI 订阅）。");
        b.append("回滚方式：清理前导出注册表与计划任务清单，可逐项还原。\n");
        b.append("4. **复核**：重新采集并与基线比对，确认无残留后再解除隔离。\n");

        b.append("\n**影响面与通知**\n");
        b.append("- 隔离会中断该终端全部网络业务，含正在运行的生产任务，必须先确认业务窗口；\n");
        b.append("- 若该终端承载对内服务，还需同步通知依赖方，避免被当成故障排查；\n");
        b.append("- 全程动作写入审计日志，可在告警详情页回看。\n");

        b.append("\n**边界说明**\n");
        b.append("本角色不判断「是否失陷」——那个结论应由威胁分析专家给出。");
        b.append("如果判断尚未成立，先回到分析角色补证据链，不要在结论空缺时直接隔离。");
        return b.toString();
    }

    private String baselineBody(Bound bound, Collector c) {
        StringBuilder b = new StringBuilder();
        b.append("基线偏差要分两类看：**该变的变了**（合法变更）与**不该变的变了**（疑似篡改）。\n\n");

        if (bound.isAgent()) {
            QueryResult stats = c.run("取该终端基线偏差统计", "基线偏差", "baselines",
                    () -> query.baselineStats(bound.id()));
            QueryResult asset = c.run("取终端属性确认版本", "终端属性", "assets/" + bound.id(),
                    () -> query.assetDetail(bound.id()));
            b.append("**现状**\n");
            b.append("- 终端：").append(bound.display()).append("\n");
            b.append("- 终端属性：").append(asset.getSummary()).append("\n");
            b.append("- 基线：").append(stats.getSummary()).append("\n");
            Map<String, Object> m = stats.asMap();
            long totalDiff = toLong(m.get("totalDiff"));
            if (totalDiff == 0) {
                b.append("\n**判断**：当前无偏差，基线处于一致状态。\n");
                c.setConclusion("该终端基线无偏差，处于一致状态");
            } else {
                b.append("\n**判断**：有 ").append(totalDiff).append(" 条偏差。按经验优先核对：");
                b.append("自启动项与计划任务（持久化）→ 系统服务（提权）→ 端口与账号（横向）。");
                b.append("进程类偏差多为正常重启，不应单独作为告警依据。\n");
                c.setConclusion("该终端有 " + totalDiff + " 条基线偏差，需按持久化/提权/横向三类逐项归因");
            }
        } else {
            c.skipped("基线偏差统计", "q.baseline.stats");
            QueryResult asset = c.run("取终端总览确认覆盖范围", "资产总览", "assets",
                    () -> query.assetStats());
            b.append("**现状**：").append(asset.getSummary()).append("\n");
            b.append("\n**判断**：未绑定具体终端，只能给出整体覆盖情况，不能判断某台机器的偏差是否正常。\n");
            c.setConclusion("未绑定终端，仅能给出基线覆盖范围，无法判定具体偏差");
        }

        b.append("\n**归因口径**\n");
        b.append("- 偏差数不再把 pid、登录时间这类每轮都变的字段算进去，所以升级后偏差数会比历史报表低，属正常；\n");
        b.append("- 若某终端长期无基线，会回退到全网模板比对，首次上报时自动落地一条本地基线；\n");
        b.append("- 重新学习基线会把当前状态当作正确状态，**在篡改未查清前不要做这一步**。");
        return b.toString();
    }

    private String complianceBody(Bound bound, AgentRole role, Collector c) {
        StringBuilder b = new StringBuilder();
        b.append("合规看两件事：**哪些条款不达标**，以及**不达标会不会影响测评结论**。\n\n");

        if (bound.isAgent()) {
            QueryResult comp = c.run("取该终端合规检查结果", "合规结果", "compliance",
                    () -> query.complianceResult(bound.id()));
            QueryResult bl = c.run("取该终端基线偏差", "基线偏差", "baselines",
                    () -> query.baselineStats(bound.id()));
            b.append("**现状**\n");
            b.append("- 终端：").append(bound.display()).append("\n");
            b.append("- 合规：").append(comp.getSummary()).append("\n");
            b.append("- 基线：").append(bl.getSummary()).append("\n");
            Map<String, Object> m = comp.asMap();
            long fails = toLong(m.get("failedStandards"));
            if (comp.getHits() == 0) {
                b.append("\n**判断**：该终端还没有合规检查结果，");
                b.append("这既不等于达标也不等于不达标，需要先下发检查再谈结论。\n");
                c.setConclusion("该终端无合规检查结果，需先下发检查");
            } else if (fails > 0) {
                b.append("\n**判断**：有 ").append(fails).append(" 份标准不达标。");
                b.append("等保测评看的是控制项是否落实，单台终端不达标通常记为「部分符合」，");
                b.append("但若同类问题覆盖多数终端，会直接影响整体结论。\n");
                c.setConclusion("该终端有 " + fails + " 份标准不达标，需先整改再谈测评结论");
            } else {
                b.append("\n**判断**：已出结果的标准均达标。注意这只代表检查项通过，不代表测评必然通过。\n");
                c.setConclusion("该终端已出结果的标准均达标");
            }
        } else {
            c.skipped("合规结果", "q.compliance.result");
            QueryResult asset = c.run("取终端总览确认覆盖范围", "资产总览", "assets",
                    () -> query.assetStats());
            b.append("**现状**：").append(asset.getSummary()).append("\n");
            b.append("\n**判断**：未绑定终端。合规是全网口径，建议先按部门看达标分布，再定位到具体终端。\n");
            c.setConclusion("未绑定终端，只能给出合规覆盖口径，不能判断具体条款");
        }

        b.append("\n**口径说明**\n");
        b.append("本角色不承诺「能过测评」——那只由测评机构出具。这里只回答「哪些项不达标、影响多大」。");
        return b.toString();
    }

    private String policyBody(Bound bound, Collector c) {
        StringBuilder b = new StringBuilder();
        if (bound.isAgent()) {
            QueryResult p = c.run("取该终端生效策略", "生效策略", "policy", () -> query.effectivePolicy(bound.id()));
            b.append("**生效策略**\n");
            b.append("- 终端：").append(bound.display()).append("\n");
            b.append("- 策略：").append(p.getSummary()).append("\n");
            b.append("\n**判断**：策略有内容不等于字段已生效。");
            b.append("USB 管控只对**新插入**设备生效，已插入的要重新插拔；");
            b.append("命令阻断的实际动作是「命中即终止进程」，不是拒绝创建。\n");
            c.setConclusion("该终端策略已下发，实际生效范围受字段与系统能力约束");
        } else {
            c.skipped("生效策略", "q.policy.effective");
            QueryResult asset = c.run("取终端总览", "资产总览", "assets", () -> query.assetStats());
            b.append("**现状**：").append(asset.getSummary()).append("\n");
            b.append("\n未绑定终端，无法核对具体策略。绑定后可判断「配了但没生效」这类问题。\n");
            c.setConclusion("未绑定终端，无法核对策略生效情况");
        }
        return b.toString();
    }

    private String assetBody(Bound bound, Collector c) {
        StringBuilder b = new StringBuilder();
        QueryResult stats = c.run("取资产总览", "资产总览", "assets", () -> query.assetStats());
        b.append("**资产总览**：").append(stats.getSummary()).append("\n");

        if (bound.isAgent()) {
            QueryResult detail = c.run("取该终端详情", "终端属性", "assets/" + bound.id(),
                    () -> query.assetDetail(bound.id()));
            b.append("\n**终端明细**：").append(detail.getSummary()).append("\n");
            Map<String, Object> base = detail.asMap().get("info") instanceof Map<?, ?> m
                    ? castMap(m)
                    : Map.of();
            if (!base.isEmpty()) {
                b.append("\n- 主机名：").append(str(base.get("hostname"))).append("\n");
                b.append("- 系统：").append(str(base.get("osType"))).append(" ").append(str(base.get("osVersion")))
                        .append("\n");
                b.append("- 使用人：").append(str(base.get("username"))).append("\n");
b.append("- IP：").append(str(base.get("ipAddress"))).append("\n");
                b.append("- 状态：").append(str(base.get("status"))).append("\n");
            }
            c.setConclusion("已取到 " + bound.display() + " 的完整属性与清单");
        } else {
            c.skipped("终端详情", "q.asset.detail");
            b.append("\n未绑定具体终端，只能给总量。绑定后可查单机的进程、端口、软件与 USB 记录。\n");
            c.setConclusion("全网终端 " + stats.getHits() + " 台，未绑定终端无法下钻单机");
        }
        return b.toString();
    }

    private String overviewBody(Bound bound, Collector c) {
        StringBuilder b = new StringBuilder();
        b.append("按「资产覆盖 → 告警态势 → 基线一致性 → 合规缺口」四条线给整体判断。\n\n");

        QueryResult asset = c.run("取资产总览", "资产总览", "assets", () -> query.assetStats());
        QueryResult alert = c.run("取告警统计", "告警态势", "alerts", () -> query.alertStats());
        QueryResult recent = c.run("取近期高危告警", "高危告警", "alerts", () -> query.recentAlerts(null, "HIGH", 5));

        b.append("**现状**\n");
        b.append("1. 覆盖：").append(asset.getSummary()).append("\n");
        b.append("2. 告警：").append(alert.getSummary()).append("\n");
        b.append("3. 近期高危：").append(recent.getSummary());
        if (recent.getHits() > 0) {
            b.append("（").append(topAlertLines(recent)).append("）");
        }
        b.append("\n");

        b.append("\n**判断**\n");
        long fresh = toLong(alert.asMap().get("new"));
        if (fresh > 20) {
            b.append("待处置积压 ").append(fresh).append(" 条，属于「处置跟不上产生」的状态，");
            b.append("优先做误报收敛比追加规则更有效。");
            c.setConclusion("待处置积压 " + fresh + " 条，当前瓶颈在处置吞吐而非检测能力");
        } else if (asset.getHits() == 0) {
            b.append("终端数为 0，说明探针尚未覆盖或上报链路未通，此时任何「无告警」结论都不成立。");
            c.setConclusion("无终端接入，当前所有态势结论不成立");
        } else {
            b.append("告警量在可控范围，重点转为覆盖率与合规缺口。");
            c.setConclusion("告警量可控，重点转向覆盖率与合规缺口");
        }

        b.append("\n**说明**：本回答只做聚合与归因，不代替单机取证。");
        b.append("要判断某台机器是否失陷，请切到「威胁分析专家」并绑定终端。");
        return b.toString();
    }

    // ==================== 工具 ====================

    private String topAlertLines(QueryResult recent) {
        List<Map<String, Object>> records = recent.asList();
        if (records.isEmpty()) {
            return "无明细";
        }
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Map<String, Object> r : records) {
            if (n++ >= 3) {
                break;
            }
            String level = str(r.get("level"));
            String type = str(r.get("threatType"));
            String agent = str(r.get("agentId"));
            String time = str(r.get("createdAt"));
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(level).append("/").append(type).append(" @").append(shortId(agent)).append(" ").append(time);
        }
        return sb.toString();
    }

    private long countAlertsByLevel(QueryResult recent, String level) {
        return recent.asList().stream()
                .filter(r -> level.equalsIgnoreCase(str(r.get("level"))))
                .count();
    }

    private static String shortId(String s) {
        if (s == null || s.isBlank()) {
            return "未知终端";
        }
        return s.length() > 8 ? s.substring(0, 8) : s;
    }

    private static long toLong(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return o == null ? 0 : Long.parseLong(o.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    /**
     * 收集器：统一处理"执行过程 + 依据"两件事，避免每个分支各写一遍。
     * 关键行为：查询失败也照样进依据列表，标 failed 并写明原因，绝不静默丢弃。
     */
    private static class Collector {

        private final List<Evidence> evidence = new ArrayList<>();
        private final List<AnswerStep> steps = new ArrayList<>();
        private int seq = 1;
        private String conclusion = "已完成查询";
        private boolean anyFailed = false;
        private boolean anyEmpty = false;

        QueryResult run(String label, String title, String drilldown, Supplier<QueryResult> supplier) {
            QueryResult r;
            try {
                r = supplier.get();
            } catch (Exception e) {
                r = QueryResult.failed("unknown", "unknown", 0, "查询异常：" + e.getMessage());
            }
            steps.add(new AnswerStep(seq++, label, r.getQueryRef(), r.getStatus(), r.getHits(), r.getCostMs()));
            String src = r.getSource();
            switch (r.getStatus()) {
                case "ok" -> evidence.add(Evidence.ok(title, src, r.getQueryRef(), r.getSummary(), r.getHits(),
                        drilldown));
                case "empty" -> {
                    anyEmpty = true;
                    evidence.add(Evidence.empty(title, src, r.getQueryRef(),
                            r.getSummary() + "（查到接口但无数据，不是查询失败）"));
                }
                default -> {
                    anyFailed = true;
                    evidence.add(Evidence.failed(title, src, r.getQueryRef(), r.getSummary()));
                }
            }
            return r;
        }

        void skipped(String label, String queryRef) {
            steps.add(new AnswerStep(seq++, label, queryRef, "skipped", 0, 0L));
        }

        void setConclusion(String s) {
            this.conclusion = s;
        }

        String conclusion() {
            return conclusion;
        }

        String worstStatus() {
            return anyFailed ? "failed" : (anyEmpty ? "empty" : "ok");
        }

        /**
         * 置信度：绑定实体 +10；查询失败 -10、无数据 -5。
         * needsBound 只在"这个问题必须落到某台机器"时才因未绑定扣分——
         * 问全网态势却因为没绑定终端而压低置信度，是没有意义的惩罚。
         */
        int confidence(Bound bound, int base, boolean needsBound) {
            int v = base;
            if (bound.present()) {
                v += 10;
            } else if (needsBound) {
                v -= 15;
            }
            if (anyFailed) {
                v -= 10;
            }
            if (anyEmpty) {
                v -= 5;
            }
            return Math.max(35, Math.min(v, 95));
        }
    }
}
