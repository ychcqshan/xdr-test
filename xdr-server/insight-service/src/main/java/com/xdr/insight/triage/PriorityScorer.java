package com.xdr.insight.triage;

import java.util.ArrayList;
import java.util.List;

/**
 * 研判优先级打分：决定「先看哪一条」。
 *
 * <p>这个类是整个主动研判里最该认真写的一段。依据是 Microsoft Security Copilot
 * 的 RCT 结论：AI 辅助带来的生产力增益 <b>83% 来自队列排序</b>，只有 17% 来自
 * 结论与解释本身。也就是说，如果排序错了，后面回答写得再好也没用——
 * 分析师会把时间花在不重要的条目上。
 *
 * <p>为什么是纯函数、不带任何 IO：排序规则必须可测、可复现。一旦混进数据库
 * 或模型调用，"为什么这条排在前面"就无法解释，也无法回归测试。
 *
 * <h3>打分维度与权重</h3>
 * 权重来自"判错成本不对称"原则：把真实威胁排到后面（漏判）的代价
 * 远高于把无害项排到前面（误升级）。所以威胁强度类指标权重最高。
 */
public final class PriorityScorer {

    /** 单项上限，避免某一个维度主导整个分数 */
    private static final int CAP_SEVERITY = 40;
    private static final int CAP_PERSISTENCE = 20;
    private static final int CAP_SCOPE = 15;
    private static final int CAP_FRESHNESS = 10;
    private static final int CAP_UNCERTAINTY = 15;

    private PriorityScorer() {
    }

    /**
     * 一条待研判项的输入特征。字段全部由取数结果直接填充，不做推断。
     */
    public static class Features {
        /** 告警等级：CRITICAL/HIGH/MEDIUM/LOW，无告警时为 null */
        public String severity;
        /** 该终端待处置告警条数 */
        public int pendingAlerts;
        /** 重复上报次数：同一异常在第几个采集批次里反复出现 */
        public int repeatBatches;
        /** 命中 ATT&CK 手法数量 */
        public int tacticCount;
        /** 取证发现的可疑项数（可疑内核模块、异常 cron 等） */
        public int suspiciousFindings;
        /** 涉及终端数（横向移动线索；1 表示单机） */
        public int affectedHosts;
        /** 距最近一次活动的小时数。越小越新鲜 */
        public int hoursSinceLastSeen;
        /** 是否曾上报过关键数据（false 表示数据缺失，"无从判断"本身也是风险） */
        public boolean hasTelemetry;
        /** 是否为外部可达资产（有公网 IP 或对外端口） */
        public boolean externallyExposed;
    }

    /**
     * @return 0-100 的优先级分
     */
    public static int score(Features f) {
        return Math.min(100, breakdown(f).stream().mapToInt(Part::points).sum());
    }

    /**
     * 打分明细：每一分都要能说清来自哪里。
     *
     * <p>返回明细而不是只返回总分，是因为前端要把"为什么它排第一"直接展示给
     * 分析师。一个没有解释的排序，分析师不会信，也就不会按它调整工作顺序——
     * 那这次的排序收益就等于零。
     */
    public static List<Part> breakdown(Features f) {
        List<Part> parts = new ArrayList<>();

        // ① 威胁强度：权重最高。CRITICAL 单独就该进队列前列。
        int severity = switch (nz(f.severity)) {
            case "CRITICAL" -> 40;
            case "HIGH" -> 28;
            case "MEDIUM" -> 14;
            case "LOW" -> 6;
            default -> 0;
        };
        if (severity > 0) {
            parts.add(new Part("告警等级 " + f.severity, severity));
        }

        // ② 重复性：每小时重复报同一异常，说明问题持续存在且未被处置。
        //    这类"看起来不严重但一直在刷"的项最容易被人工忽略，恰恰要往前提。
        if (f.repeatBatches > 1) {
            int p = Math.min(CAP_PERSISTENCE, f.repeatBatches * 4);
            parts.add(new Part("跨 " + f.repeatBatches + " 个采集批次重复出现", p));
        }

        // ③ 攻击链广度：命中手法越多，越可能不是孤立事件。
        if (f.tacticCount > 0) {
            int p = Math.min(12, f.tacticCount * 4);
            parts.add(new Part("命中 " + f.tacticCount + " 个 ATT&CK 手法", p));
        }

        // ④ 取证可疑项：这是"证据"而非"信号"，权重略低于等级但更可信。
        if (f.suspiciousFindings > 0) {
            int p = Math.min(10, f.suspiciousFindings);
            parts.add(new Part("取证可疑项 " + f.suspiciousFindings + " 个", p));
        }

        // ⑤ 影响范围：涉及多台说明可能已横向移动
        if (f.affectedHosts > 1) {
            int p = Math.min(CAP_SCOPE, 5 + f.affectedHosts);
            parts.add(new Part("涉及 " + f.affectedHosts + " 台终端", p));
        }

        // ⑥ 外网可达：暴露面越大，被利用的后果越重
        if (f.externallyExposed) {
            parts.add(new Part("资产对外网暴露", 8));
        }

        // ⑦ 新鲜度：刚发生的优先。超过 72 小时的降权，
        //    因为老告警往往已被处置或已失去时效。
        if (f.hoursSinceLastSeen <= 1) {
            parts.add(new Part("1 小时内仍有活动", CAP_FRESHNESS));
        } else if (f.hoursSinceLastSeen <= 24) {
            parts.add(new Part("24 小时内仍有活动", 6));
        } else if (f.hoursSinceLastSeen > 72) {
            parts.add(new Part("超过 72 小时无新活动", -6));
        }

        // ⑧ 数据缺失：这不是"没问题"，而是"无从判断"。
        //    "无法判断"必须进队列，否则最深的风险恰好在盲区里。
        if (!f.hasTelemetry) {
            parts.add(new Part("关键遥测缺失，无法判断", CAP_UNCERTAINTY));
        }

        return parts;
    }

    /** 由分数映射风险等级，供列表着色与筛选 */
    public static String riskLevel(int score) {
        if (score >= 70) {
            return "CRITICAL";
        }
        if (score >= 45) {
            return "HIGH";
        }
        if (score >= 20) {
            return "MEDIUM";
        }
        return "LOW";
    }

    /**
     * 是否允许「自动关闭」（不再占用人的注意力）。
     *
     * <p>这是一条硬规则，不是启发式：<b>只允许自动关闭"确定无害"的项，
     * 任何有风险信号的项一律升级给人</b>。理由是判错成本不对称——
     * 漏掉一个真实威胁的损失远大于让分析师多看一条误报。
     * 所有主流产品（Microsoft / CrowdStrike / Google）都守这条线，
     * Databricks 甚至只把它限定在低危队列上。
     *
     * <p>因此这里的条件是"与"，不是"或"：必须同时满足低分、无高危等级、
     * 无重复、无取证可疑项、无攻击手法命中，才允许自动关闭。
     * 少判一个条件，就等于放一条真实威胁悄悄过去。
     */
    public static boolean autoClosable(Features f) {
        int s = score(f);
        return s < 20
                && !"CRITICAL".equals(nz(f.severity))
                && !"HIGH".equals(nz(f.severity))
                && f.repeatBatches <= 1
                && f.tacticCount == 0
                && f.suspiciousFindings == 0
                && f.affectedHosts <= 1;
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim().toUpperCase();
    }

    /** 打分的一条依据：说清来源与分值，前端逐条展示 */
    public record Part(String reason, int points) {
    }
}
