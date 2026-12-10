package com.xdr.insight.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置目录：2 种视角 / 5 个角色 + 7 个只读 Skill。
 * 这一层是编译期常量而不是数据库表 —— 角色与查询是"可信边界"的一部分，
 * 允许运行时改就等于允许改权限边界。可扩展的是 Skill 注册（S3），不是这里的白名单。
 */
public final class Catalog {

    private Catalog() {
    }

    // ---------------- Skill ----------------

    public static final String SK_ASSET_STATS = "asset.stats";
    public static final String SK_ASSET_DETAIL = "asset.detail";
    public static final String SK_ALERT_STATS = "alert.stats";
    public static final String SK_ALERT_RECENT = "alert.recent";
    public static final String SK_BASELINE_STATS = "baseline.stats";
    public static final String SK_COMPLIANCE_RESULT = "compliance.result";
    public static final String SK_POLICY_EFFECTIVE = "policy.effective";

    private static final Map<String, Skill> SKILLS = new LinkedHashMap<>();

    static {
        add(new Skill(SK_ASSET_STATS, "资产总览", "终端总数、在线离线分布与版本构成", "read",
                "asset-service", "q.asset.stats", true));
        add(new Skill(SK_ASSET_DETAIL, "单机详情", "指定终端的属性、进程、端口与软件清单", "read",
                "asset-service", "q.asset.detail", true));
        add(new Skill(SK_ALERT_STATS, "告警统计", "告警总量、新增、等级分布与 7 日趋势", "read",
                "threat-service", "q.alert.stats", true));
        add(new Skill(SK_ALERT_RECENT, "近期告警", "按等级与状态取近期告警明细", "read",
                "threat-service", "q.alert.recent", true));
        add(new Skill(SK_BASELINE_STATS, "基线偏差", "指定终端的基线偏差数量与类型分布", "read",
                "baseline-service", "q.baseline.stats", true));
        add(new Skill(SK_COMPLIANCE_RESULT, "合规结果", "指定终端的等保检查项与得分", "read",
                "compliance-service", "q.compliance.result", true));
        add(new Skill(SK_POLICY_EFFECTIVE, "策略生效", "指定终端实际生效的策略内容与版本", "read",
                "policy-service", "q.policy.effective", true));
    }

    private static void add(Skill s) {
        SKILLS.put(s.getId(), s);
    }

    public static List<Skill> skills() {
        return new ArrayList<>(SKILLS.values());
    }

    public static Skill skill(String id) {
        return SKILLS.get(id);
    }

    // ---------------- 角色（两种视角） ----------------

    private static final Map<String, AgentRole> ROLES = new LinkedHashMap<>();

    static {
        // ===== 管理视角：给领导与安全负责人，回答"要不要管、谁负责、投多少" =====
        role(new AgentRole(
                "overview", "运营总览专家", AgentRole.PERSPECTIVE_MANAGE, "领导 / 安全负责人",
                "态势 · 趋势 · 整改归属",
                "回答整体态势、风险趋势、工作量的投入产出，以及整改该推动谁",
                "不出具单机取证结论（证据链判断交给威胁分析专家），也不给具体命令行",
                List.of(SK_ASSET_STATS, SK_ALERT_STATS, SK_ALERT_RECENT, SK_BASELINE_STATS,
                        SK_COMPLIANCE_RESULT, SK_POLICY_EFFECTIVE),
                List.of("本周风险是升还是降", "哪些部门需要推动整改", "安全投入产出怎么算")));

        role(new AgentRole(
                "governance", "安全治理专家", AgentRole.PERSPECTIVE_MANAGE, "领导 / 合规负责人",
                "等保差距 · 责任划分 · 汇报口径",
                "回答合规差距有多大、整改该谁牵头、汇报时讲哪三个数、大致要投多少人力",
                "不承诺测评结论（那只由测评机构出具），也不落到单台终端的配置项",
                List.of(SK_ASSET_STATS, SK_COMPLIANCE_RESULT, SK_BASELINE_STATS, SK_ALERT_STATS),
                List.of("等保测评能不能过", "整改要花多少人力", "汇报时该讲哪三个数")));

        // ===== 运营视角：给安全运营与运维，回答"现象在哪、怎么确认、按什么顺序动手" =====
        role(new AgentRole(
                "threat", "威胁分析专家", AgentRole.PERSPECTIVE_OPS, "安全运营 / 应急响应",
                "研判 · 证据链 · ATT&CK",
                "回答某台终端是否失陷、证据链是否成立、对应哪个 ATT&CK 手法",
                "不直接执行隔离或阻断（处置顺序交给应急处置专家）",
                List.of(SK_ASSET_DETAIL, SK_ALERT_STATS, SK_ALERT_RECENT, SK_BASELINE_STATS),
                List.of("这台机器的外联有 C2 心跳特征吗", "这条告警为什么判成 P0", "同 IP 的另外几台要不要一起排查")));

        role(new AgentRole(
                "response", "应急处置专家", AgentRole.PERSPECTIVE_OPS, "应急响应 / 值班人员",
                "处置顺序 · 影响面 · 回滚",
                "回答先做什么后做什么、每一步影响哪些业务、失败怎么回滚",
                "不判断「是否失陷」（判断由威胁分析专家给出，本角色只在判断成立后编顺序）",
                List.of(SK_ASSET_DETAIL, SK_ALERT_RECENT, SK_POLICY_EFFECTIVE),
                List.of("隔离和取证的可回滚顺序", "隔离会影响哪些业务", "执行前需要通知谁")));

        role(new AgentRole(
                "compliance", "基线合规专家", AgentRole.PERSPECTIVE_OPS, "安全运营 / 系统管理员",
                "偏差归因 · 条款映射 · 整改清单",
                "回答基线偏差是否正常、对应哪条等保要求、整改该改哪一项",
                "不代替整改执行，也不承诺测评结论（只能给影响判断）",
                List.of(SK_BASELINE_STATS, SK_COMPLIANCE_RESULT, SK_ASSET_STATS),
                List.of("这台终端的基线偏差正常吗", "Win7 终端缺哪些合规项", "哪些偏差可以先不动")));
    }

    private static void role(AgentRole r) {
        ROLES.put(r.getId(), r);
    }

    public static List<AgentRole> roles() {
        return new ArrayList<>(ROLES.values());
    }

    public static List<AgentRole> rolesOf(String perspective) {
        List<AgentRole> out = new ArrayList<>();
        for (AgentRole r : ROLES.values()) {
            if (perspective == null || perspective.isBlank() || perspective.equals(r.getPerspective())) {
                out.add(r);
            }
        }
        return out;
    }

    public static AgentRole role(String id) {
        AgentRole r = ROLES.get(id);
        return r != null ? r : ROLES.get("threat");
    }

    public static boolean hasRole(String id) {
        return id != null && ROLES.containsKey(id);
    }

    /** 默认角色：按视角取第一个，保证"选了管理视角但角色还是运营角色"这类不一致不会出现 */
    public static AgentRole defaultRoleOf(String perspective) {
        if (AgentRole.PERSPECTIVE_MANAGE.equals(perspective)) {
            return ROLES.get("overview");
        }
        return ROLES.get("threat");
    }
}
