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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 回答引擎：意图 → 角色/视角 → 查询计划 → 取数 → 装配。
 * <p>
 * 全链路确定性代码：意图识别、取数、结论、依据、动作没有一步依赖大模型。
 * 模型只在最后一步接管"措辞"（{@link LlmAnswerEnhancer}），所以即使模型完全不可用，
 * 结论、依据、动作三段仍然齐全 —— 降级是体验降级，不是能力降级。
 * <p>
 * 视角决定"同一份事实怎么讲"：管理视角算影响面、工作量、决策项与汇报口径；
 * 运营视角给复核入口、验证方式与操作顺序。事实层完全共用，不会出现两套数字。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnswerEngine {

    private final InsightQueryClient query;
    private final LlmAnswerEnhancer enhancer;

    public InsightAnswer answer(String question, AgentRole role, Bound bound, String lastIntent) {
        long t0 = System.currentTimeMillis();
        InsightAnswer ans = new InsightAnswer();
        ans.setAgentRole(role.getId());
        ans.setPerspective(role.getPerspective());
        ans.setMode("rule");

        Intent.Result ir = Intent.detect(question, lastIntent);
        String intent = ir.inherited() ? ir.intent() : Intent.forRole(ir.intent(), role.getId());
        ans.setIntent(intent);

        Collector c = new Collector();
        String body;
        String conclusion;
        int confidence;

        switch (intent) {
            case Intent.INTRUSION -> {
                body = intrusionBody(question, role, bound, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 60, true);
                if (role.isManage()) {
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "APPROVE_FORENSICS",
                            "批准只读取证（待审批）", "低", "只读操作，不影响业务，建议立即批准", true));
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "APPROVE_ISOLATE",
                            "批准隔离（待审批）", "高", "会中断该终端网络业务，需业务方确认窗口", true));
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "REPORT_EVENT",
                            "按安全事件上报（待确认）", "中", "进入事件流程，需要安全负责人签字", true));
                } else if ("response".equals(role.getId())) {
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
                body = complianceBody(question, bound, role, c);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 60, role.isManage() ? false : true);
                ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "REPORT",
                        role.isManage() ? "生成整改任务清单（待确认）" : "生成整改清单（待确认）", "低",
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
                body = overviewBody(bound, c, question);
                conclusion = c.conclusion();
                confidence = c.confidence(bound, 55, false);
                if (role.isManage()) {
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "WEEKLY_REPORT",
                            "生成本周态势周报（待确认）", "低", "只导出报表，不改动任何终端配置", true));
                    ans.getActions().add(new InsightAction("act-" + System.nanoTime(), "RECTIFY_TASK",
                            "向责任部门下发整改任务（待确认）", "中", "需要先补齐资产归属字段，否则无法指派责任人", true));
                }
            }
        }

        if (!"ok".equals(c.worstStatus()) && confidence > 80) {
            confidence = 80;
        }
        ans.setConclusion(conclusion);
        ans.setConfidence(Math.min(confidence, 95));

        String intro = role.isManage()
                ? "从**管理视角**看，这一轮只回答三件事：风险是升还是降、影响面有多大、下一步该拍什么板。技术细节都在「依据」里，看不看都不影响结论。\n\n"
                : "从**运营视角**看，这一轮落到三件事：现象在哪、怎么复核、按什么顺序动手。全部查询只读，不产生任何变更。\n\n";
        String tail = role.isManage() ? manageTail(intent, role, bound, c) : opsTail(intent, role, bound, c);
        ans.setBody(intro + body + (tail.isBlank() ? "" : "\n\n" + tail));
        ans.setFollowUps(followUps(role, intent, bound));
        ans.setEvidence(c.evidence);
        ans.setSteps(c.steps);

        // 措辞层：事实已全部装配完毕，才有资格交给模型。
        // 模型只能改"怎么说"，改不了结论、依据、动作与数字（守卫在 enhancer 里）。
        enhancer.enhance(question, role, bound, ans);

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
            c.setConclusion(bound.display() + " 存在 " + critical + " 条严重级告警，倾向「疑似失陷，待证据链确认」");
        } else if (high > 0) {
            b.append("近期有 ").append(high).append(" 条高危但无严重级告警，倾向「可疑但未确认」，");
            b.append("建议先排除误报（白名单、运维窗口）再定级。");
            c.setConclusion(bound.display() + " 有 " + high + " 条高危告警，暂无严重级，倾向「可疑待确认」");
        } else if (baseline != null && baseline.getHits() > 0) {
            b.append("近期无高危告警，但基线有 ").append(baseline.getHits())
                    .append(" 条偏差。偏差本身不等于入侵，需先确认是否处于合法变更窗口。");
            c.setConclusion(bound.display() + " 无高危告警，但有 " + baseline.getHits() + " 条基线偏差，倾向「变更待确认」");
        } else {
            b.append("当前可见数据未发现失陷迹象。**但这个结论受采集完整度约束**：");
            b.append("若终端为 Win7 或未开审核策略，部分手法本就采不到，不能等同「干净」。");
            c.setConclusion(bound.display() + " 当前可见数据未发现失陷迹象，结论受采集完整度约束");
        }
        c.fact("recentCount", recent.getHits());
        c.fact("recentCritical", critical);
        c.fact("recentHigh", high);

        b.append("\n\n**理解过程**\n");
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
            c.fact("diffTotal", totalDiff);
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

    private String complianceBody(String question, Bound bound, AgentRole role, Collector c) {
        StringBuilder b = new StringBuilder();
        boolean manage = role.isManage();
        String focus = complianceFocus(question);
        b.append(manage
                ? "合规对管理视角只算两件事：**差距有多大**、**整改该谁牵头**。条款细节放在依据里。\n\n"
                : "合规看两件事：**哪些条款不达标**，以及**不达标会不会影响测评结论**。\n\n");

        if (bound.isAgent() && !manage) {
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
            c.fact("compFails", fails);
            c.fact("compTotal", comp.getHits());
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
            QueryResult alert = c.run("取告警统计作为风险侧对照", "告警态势", "alerts",
                    () -> query.alertStats());
            b.append("**现状**\n");
            b.append("- 覆盖：").append(asset.getSummary()).append("\n");
            b.append("- 风险侧对照：").append(alert.getSummary()).append("\n");
            long totalTerm = toLong(asset.asMap().get("total"));
            b.append("\n**判断**：本轮按全网口径回答");
            if (bound.present()) {
                b.append("（会话已绑定 ").append(bound.display()).append("，单机条款明细请切到「基线合规专家」）");
            }
            b.append("。合规要落到「谁整改」必须先有单机检查结果；");
            b.append("当前资产库未维护部门归属，按部门归责暂时做不到，这是数据缺口不是判断缺口。\n");
            String conclusion;
            if ("exam".equals(focus)) {
                conclusion = "全网 " + totalTerm + " 台终端尚无单机合规检查结果，测评前必须先补举证材料";
            } else if ("effort".equals(focus)) {
                conclusion = "整改人力需先补齐资产归属与检查结果，当前估算会严重偏低";
            } else if ("owner".equals(focus)) {
                conclusion = "按部门归责受资产归属字段约束，当前只能给「安全牵头、管理员执行」的通用分工";
            } else {
                conclusion = "全网 " + totalTerm + " 台终端的合规覆盖已盘点，按部门归责受资产归属字段约束";
            }
            c.setConclusion(conclusion);
        }

        b.append("\n**口径说明**\n");
        b.append("本角色不承诺「能过测评」——那只由测评机构出具。这里只回答「哪些项不达标、影响多大」。");

        // 同一角色下不同问法要给不同落点，否则"问什么都一样"会让演示失真
        long compTotal = c.num("compTotal");
        long fails = c.num("compFails");
        if ("exam".equals(focus)) {
            b.append("\n\n**关于「能不能过测评」**\n");
            if (compTotal > 0) {
                b.append("系统里能举证的控制项 ").append(compTotal).append(" 份，不达标 ").append(fails)
                        .append(" 份。测评看的是控制项是否落实且有证据，单台终端通过不等于整体通过。");
            } else {
                b.append("目前没有单机检查结果，说明按控制项逐条举证的材料还没攒齐——");
                b.append("这在测评现场会直接被判「无法提供证据」，比某个条款不达标更致命。");
            }
            b.append("建议顺序：先补检查与留痕 → 再补不达标项 → 最后做一次全量自评，之后再去约测评。");
        } else if ("effort".equals(focus)) {
            b.append("\n\n**关于「要投多少人力」**\n");
            if (compTotal > 0 && fails > 0) {
                b.append("按单台 0.5–1 人日、不达标 ").append(fails).append(" 项估算，整改约 ")
                        .append(Math.max(1, fails * 2)).append(" 人日（含复核），不含跨部门协调时间。");
            } else {
                b.append("人力估算的前提是资产归属与检查结果齐全；当前这两项都缺，");
                b.append("此时给出的工时会严重偏低，不建议用它做预算。");
            }
        } else if ("owner".equals(focus)) {
            b.append("\n\n**关于「谁来整改」**\n");
            b.append("整改归责要求资产库有部门与责任人字段；当前资产库这两个字段为空，");
            b.append("所以只能按「安全牵头、系统管理员执行」的通用分工，无法点名到部门。");
        }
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

    private String overviewBody(Bound bound, Collector c, String question) {
        StringBuilder b = new StringBuilder();
        b.append("按「资产覆盖 → 告警态势 → 基线一致性 → 合规缺口」四条线给整体判断。\n\n");

        QueryResult asset = c.run("取资产总览", "资产总览", "assets", () -> query.assetStats());
        QueryResult alert = c.run("取告警统计", "告警态势", "alerts", () -> query.alertStats());
        QueryResult recent = c.run("取近期高危告警", "高危告警", "alerts", () -> query.recentAlerts(null, "HIGH", 5));

        long total = toLong(asset.asMap().get("total"));
        long online = toLong(asset.asMap().get("online"));
        long fresh = toLong(alert.asMap().get("new"));
        c.fact("assetTotal", total);
        c.fact("assetOnline", online);
        c.fact("alertNew", fresh);
        c.fact("alertTotal", toLong(alert.asMap().get("total")));
        c.fact("recentHigh", recent.getHits());

        b.append("**现状**\n");
        b.append("1. 覆盖：").append(asset.getSummary()).append("\n");
        b.append("2. 告警：").append(alert.getSummary()).append("\n");
        b.append("3. 近期高危：").append(recent.getSummary());
        if (recent.getHits() > 0) {
            b.append("（").append(topAlertLines(recent)).append("）");
        }
        b.append("\n");

        b.append("\n**判断**\n");
        if (total > 0 && online == 0) {
            b.append("终端 ").append(total).append(" 台全部离线，采集链路是断的。");
            b.append("此时任何「无风险」结论都不成立，先修上报再谈态势。\n");
            c.setConclusion("终端 " + total + " 台全部离线，采集链路中断，态势结论不成立");
        } else if (fresh > 20) {
            b.append("待处置积压 ").append(fresh).append(" 条，属于「处置跟不上产生」的状态，");
            b.append("优先做误报收敛比追加规则更有效。");
            c.setConclusion("待处置积压 " + fresh + " 条，当前瓶颈在处置吞吐而非检测能力");
        } else if (total == 0) {
            b.append("终端数为 0，说明探针尚未覆盖或上报链路未通，此时任何「无告警」结论都不成立。");
            c.setConclusion("无终端接入，当前所有态势结论不成立");
        } else {
            b.append("告警量在可控范围，重点转为覆盖率与合规缺口。");
            c.setConclusion("告警量可控，重点转向覆盖率与合规缺口");
        }

        String q = question == null ? "" : question.toLowerCase();
        if (q.contains("投入") || q.contains("产出") || q.contains("预算") || q.contains("成本")) {
            b.append("\n\n**投入产出怎么算**\n");
            b.append("- 投入：按每 4 条告警 1 小时处置估算，当前待处置 ").append(fresh).append(" 条约需 ")
                    .append(Math.max(1, fresh / 4)).append(" 小时；再加每日巡检与报表约 0.5 人日。\n");
            b.append("- 产出看三个指标：**闭环率**（已处置/总数）、**平均处置时长**、**误报率**。");
            b.append("这三个数比「告警总量」更能说明价值——告警多不代表防得住。\n");
            b.append("- 当前瓶颈在处置吞吐：积压 ").append(fresh).append(" 条超出编制负荷时，");
            b.append("要么加人，要么收敛误报，光加规则只会让积压更大。\n");
        }
        if (q.contains("部门") || q.contains("整改") || q.contains("谁负责")) {
            b.append("\n\n**关于「推动哪个部门整改」**\n");
            b.append("整改归责依赖资产库的部门与责任人字段，当前这两个字段为空，无法点名到部门。");
            b.append("这是数据缺口，不是判断缺口：补齐归属后同一套数据就能出部门清单。\n");
        }

        b.append("\n**说明**：本回答只做聚合与归因，不代替单机取证。");
        b.append("要判断某台机器是否失陷，请切到「威胁分析专家」并绑定终端。");
        return b.toString();
    }

    // ==================== 视角补充 ====================

    /** 管理视角补充：影响面 / 工作量 / 决策项 / 汇报口径 —— 领导只关心这四行 */
    private String manageTail(String intent, AgentRole role, Bound bound, Collector c) {
        StringBuilder b = new StringBuilder("**管理口径**\n");
        switch (intent) {
            case Intent.OVERVIEW -> {
                long total = c.num("assetTotal");
                long online = c.num("assetOnline");
                long fresh = c.num("alertNew");
                b.append("- 覆盖面：").append(total).append(" 台终端纳入监测，在线 ").append(online)
                        .append(" 台（").append(rate(online, total)).append("）。\n");
                b.append("- 处置量：待处置 ").append(fresh).append(" 条，按现有 2 人运营编制估算，")
                        .append(workloadHint(fresh)).append("。\n");
                b.append("- 决策项：");
                if (total > 0 && online == 0) {
                    b.append("① 先恢复离线终端上报（这是当前唯一阻塞项）；② 暂缓新增检测规则；③ 恢复后再谈整改排期。\n");
                } else {
                    b.append("① 把「待处置清零率」定为本周唯一考核项；② 误报收敛优先于新增规则；③ 逾期未处置升级到部门负责人。\n");
                }
                b.append("- 汇报口径：「本周 ").append(total).append(" 台终端纳入监测，在线 ").append(online)
                        .append(" 台；待处置告警 ").append(fresh)
                        .append(" 条，瓶颈在处置吞吐不在检测能力。」\n");
            }
            case Intent.INTRUSION -> {
                long critical = c.num("recentCritical");
                long high = c.num("recentHigh");
                String target = bound.present() ? bound.display() : "全网（未绑定终端）";
                b.append("- 影响对象：").append(target).append("；严重级 ").append(critical)
                        .append(" 条、高危 ").append(high).append(" 条。\n");
                b.append("- 处置量：单机取证约 30–90 秒，隔离审批到执行约 15 分钟，清理与复核需 0.5–1 人日。\n");
                b.append("- 决策项：① 是否批准立即取证（只读，无业务影响，建议批准）；");
                b.append("② 是否批准隔离（影响业务，需业务方确认窗口）；③ 是否按安全事件上报。\n");
                b.append("- 汇报口径：「").append(target).append("出现 ").append(critical + high)
                        .append(" 条高危及以上告警，已启动只读取证，隔离待业务窗口确认，不影响当前生产。」\n");
            }
            case Intent.RESPONSE -> {
                b.append("- 影响面：按「取证 → 隔离 → 清理 → 复核」四步执行，隔离期间该终端网络业务全部中断。\n");
                b.append("- 处置量：取证 1–2 分钟、清理 0.5 人日、复核 0.5 人日，合计约 1 人日。\n");
                b.append("- 决策项：① 确认业务停机窗口；② 指定处置负责人与业务对接人；③ 决定是否同步上报。\n");
                b.append("- 汇报口径：「处置按取证优先原则编排，业务影响约一个班次，每步均可回滚。」\n");
            }
            case Intent.BASELINE -> {
                long diff = c.num("diffTotal");
                b.append("- 规模：当前偏差 ").append(c.str("diffTotal", "未绑定终端，规模未知"))
                        .append(c.str("diffTotal", "").isBlank() ? "" : " 条")
                        .append(diff > 0 ? "（需逐项归因，不能直接当漏洞数）" : "").append("。\n");
                b.append("- 工作量：按每台 0.5 小时核对估算，10 台规模约 1 人日。\n");
                b.append("- 决策项：① 先确认是否处于合法变更窗口；② 明确「重新学习基线」的审批人；③ 把偏差归因纳入月度例会。\n");
                b.append("- 汇报口径：「偏差多为正常运维变更，已要求逐项归因，未查清前不做基线重置。」\n");
            }
            case Intent.COMPLIANCE -> {
                long fails = c.num("compFails");
                long compTotal = c.num("compTotal");
                if (compTotal == 0) {
                    b.append("- 差距：本轮按全网口径盘点，未取单机检查明细（切到「基线合规专家」可看具体条款）。\n");
                    b.append("- 工作量：以资产归属补齐为前提；归属字段缺失时整改无法指派，先补数据再谈工时。\n");
                    b.append("- 决策项：① 补齐资产部门与责任人字段；② 明确测评前时间节点；③ 对暂不整改项做书面风险接受。\n");
                    b.append("- 汇报口径：「合规已按全网口径盘点，具体条款差距与整改工时需补齐资产归属后形成清单。」\n");
                } else if (fails == 0) {
                    b.append("- 差距：已出结果的标准 ").append(compTotal).append(" 份，暂无不达标项。\n");
                    b.append("- 工作量：本轮无需整改工时；建议把检查项固化为月度自检，避免临时突击。\n");
                    b.append("- 决策项：① 保持检查节奏；② 抽查结果真实性；③ 测评前做一次全量复核。\n");
                    b.append("- 汇报口径：「已出结果的标准全部达标，检查已固化为月度自检，测评前再做一次全量复核。」\n");
                } else {
                    b.append("- 差距：已出结果的标准 ").append(compTotal).append(" 份，不达标 ").append(fails).append(" 份。\n");
                    b.append("- 工作量：单台整改约 0.5–1 人日，按不达标项推算整体整改约 ")
                            .append(Math.max(1, fails * 2)).append(" 人日（含复核）。\n");
                    b.append("- 决策项：① 指定整改牵头部门（安全牵头、系统管理员执行）；② 明确测评前的时间节点；③ 对暂不整改项做书面风险接受。\n");
                    b.append("- 汇报口径：「等保控制项已逐条比对，不达标 ").append(fails).append(" 项已形成清单并明确责任部门，测评前完成闭环。」\n");
                }
            }
            case Intent.POLICY -> {
                b.append("- 覆盖面：策略已下发到绑定终端；未绑定终端时只能看总体订阅情况。\n");
                b.append("- 决策项：① 是否统一下发 USB 管控；② 是否将命令阻断设为强制；③ 明确变更后的验证责任人。\n");
                b.append("- 汇报口径：「策略已下发，实际生效受终端系统能力约束，已安排逐台验证。」\n");
            }
            default -> {
                long total = c.num("assetTotal");
                long online = c.num("assetOnline");
                if (total > 0) {
                    b.append("- 覆盖率：").append(online).append("/").append(total).append("（")
                            .append(rate(online, total)).append("）。\n");
                }
                b.append("- 决策项：① 补齐资产归属字段（部门/责任人），否则整改无法归责；② 统一终端版本，减少兼容性缺口。\n");
                b.append("- 汇报口径：「资产台账已建立，归属字段待补齐，补齐后可按部门出整改清单。」\n");
            }
        }
        return b.toString();
    }

    /** 运营视角补充：复核入口 / 验证方式 / 注意事项 —— 值班同学照着做就能落地 */
    private String opsTail(String intent, AgentRole role, Bound bound, Collector c) {
        StringBuilder b = new StringBuilder("**操作路径**\n");
        switch (intent) {
            case Intent.OVERVIEW -> {
                b.append("- 复核入口：仪表盘看总量，告警列表按 `status=NEW` 过滤看积压，资产列表按 `status=OFFLINE` 找掉线终端。\n");
                b.append("- 验证方式：随机抽 3 台离线终端看 `lastHeartbeat`，确认是网络中断还是探针退服。\n");
                b.append("- 注意：离线终端的告警数不会更新，趋势图会「假性下降」，不能据此判断风险降低。\n");
            }
            case Intent.INTRUSION -> {
                b.append("- 复核入口：告警列表按 `agentId` 过滤 → 进告警详情看命令行与外联 IP → 资产详情看进程/端口/软件。\n");
                b.append("- 验证方式：① 命令行是否构成完整攻击链；② 外联 IP 是否与告警情报一致；③ 基线偏差是否同期出现。\n");
                b.append("- 注意：Win7 或未开审核策略的终端采不到 4688，"
                        + "「没有命令行告警」不等于「没有执行过」，要用取证包补。\n");
            }
            case Intent.RESPONSE -> {
                b.append("- 复核入口：告警详情 → 处置记录；策略页确认隔离策略是否命中该终端。\n");
                b.append("- 验证方式：隔离后从服务端 ping 该终端应不通、管理通道仍在；解除隔离 1 分钟内应恢复。\n");
                b.append("- 注意：不要用关机代替隔离（丢内存证据）；清理前先导出注册表与计划任务清单。\n");
            }
            case Intent.BASELINE -> {
                b.append("- 复核入口：基线页 → 该终端偏差明细，按「自启动项 / 计划任务 / 服务 / 端口」逐类看。\n");
                b.append("- 验证方式：把偏差项与变更单、补丁记录、运维窗口对照，能对上就是合法变更。\n");
                b.append("- 注意：进程类偏差多数是正常重启导致；`VOLATILE_FIELDS` 已剔除 pid、登录时间这类易变字段。\n");
            }
            case Intent.COMPLIANCE -> {
                b.append("- 复核入口：合规页按终端查看检查项，逐条对照等保控制项。\n");
                b.append("- 验证方式：整改后重新下发检查，`status` 从 FAIL 转 PASS 才算闭环，不要只看配置改没改。\n");
                b.append("- 注意：检查项通过不等于测评通过，测评结论由测评机构出具。\n");
            }
            case Intent.POLICY -> {
                b.append("- 复核入口：策略页 → 生效查询，输入 `agentId` 看实际下发的配置体与版本。\n");
                b.append("- 验证方式：USB 管控对新插入设备生效，需拔插一次再观察；命令阻断看进程是否被终止。\n");
                b.append("- 注意：「已下发」与「已生效」是两件事，字段受终端系统版本约束。\n");
            }
            default -> {
                b.append("- 复核入口：资产列表 → 终端详情，看进程/端口/软件/补丁四类清单。\n");
                b.append("- 验证方式：核对 `lastHeartbeat` 与 `agentVersion`，确认探针在跑且版本一致。\n");
                b.append("- 注意：单机清单是快照不是实时，判断前先确认上报时间。\n");
            }
        }
        return b.toString();
    }

    /** 合规类问题再细分落点：测评、人力、归责。同一角色不能问什么都答一样 */
    private String complianceFocus(String question) {
        String q = question == null ? "" : question.toLowerCase();
        if (q.contains("测评") || q.contains("能不能过") || q.contains("能过")) {
            return "exam";
        }
        if (q.contains("人力") || q.contains("工时") || q.contains("投入") || q.contains("多少")) {
            return "effort";
        }
        if (q.contains("部门") || q.contains("谁负责") || q.contains("谁牵头") || q.contains("归责")
                || q.contains("整改")) {
            return "owner";
        }
        return null;
    }

    private String rate(long part, long total) {
        if (total <= 0) {
            return "—";
        }
        return String.format("%.0f%%", part * 100.0 / total);
    }

    private String workloadHint(long fresh) {
        if (fresh <= 0) {
            return "当前无需额外投入";
        }
        long hours = Math.max(1, fresh / 4);
        return "约需 " + hours + " 小时处置工时（按每 4 条 1 小时估算）";
    }

    // ==================== 追问建议 ====================

    private List<String> followUps(AgentRole role, String intent, Bound bound) {
        boolean manage = role.isManage();
        List<String> out = new ArrayList<>();
        switch (intent) {
            case Intent.OVERVIEW -> out.addAll(manage
                    ? List.of("待处置积压集中在哪些终端", "整改完成率怎么算", "要不要增加运营人力")
                    : List.of("列出所有离线终端", "按等级看近期告警", "哪些终端没有基线"));
            case Intent.INTRUSION -> out.addAll(manage
                    ? List.of("这次要不要按安全事件上报", "影响面涉及哪些业务", "收尾需要多少人力")
                    : List.of("把该终端的告警明细列出来", "同 IP 还有哪些终端在连", "取证包里有什么"));
            case Intent.RESPONSE -> out.addAll(manage
                    ? List.of("隔离要停多久业务", "谁有权批准隔离", "回滚失败怎么办")
                    : List.of("取证和隔离的先后顺序", "隔离会影响哪些业务", "执行前要通知谁"));
            case Intent.BASELINE -> out.addAll(manage
                    ? List.of("偏差集中在哪些部门", "要不要统一重新学习基线", "这类偏差的历史趋势")
                    : List.of("把这台机器的偏差明细列出来", "哪些偏差可以先不动", "Win7 终端缺哪些合规项"));
            case Intent.COMPLIANCE -> out.addAll(manage
                    ? List.of("整改人力怎么估", "哪些项可以先不改", "测评前还差哪几步")
                    : List.of("这台终端的基线偏差正常吗", "Win7 终端缺哪些合规项", "哪些偏差可以先不动"));
            case Intent.POLICY -> out.addAll(manage
                    ? List.of("策略覆盖率是多少", "哪些终端未生效", "要不要统一推送")
                    : List.of("这台终端生效了什么策略", "命令阻断是怎么生效的", "USB 管控要重新插拔吗"));
            default -> out.addAll(manage
                    ? List.of("哪些终端长期离线", "Win7 占比多少", "资产台账能导出吗")
                    : List.of("这台机器的进程和端口", "最近有没有可疑外联", "这台机器的基线偏差"));
        }
        if (!bound.present()) {
            out.add(0, manage ? "先告诉我整体覆盖情况" : "这台机器的外联有 C2 心跳特征吗");
        }
        return out.subList(0, Math.min(3, out.size()));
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
     * 收集器：统一处理"执行过程 + 依据 + 关键数字"三件事，避免每个分支各写一遍。
     * 关键行为：查询失败也照样进依据列表，标 failed 并写明原因，绝不静默丢弃。
     */
    private static class Collector {

        private final List<Evidence> evidence = new ArrayList<>();
        private final List<AnswerStep> steps = new ArrayList<>();
        private final Map<String, Object> facts = new LinkedHashMap<>();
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

        void fact(String key, Object value) {
            if (value != null) {
                facts.put(key, value);
            }
        }

        long num(String key) {
            return toLong(facts.get(key));
        }

        String str(String key, String fallback) {
            Object v = facts.get(key);
            return v == null ? fallback : String.valueOf(v);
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
