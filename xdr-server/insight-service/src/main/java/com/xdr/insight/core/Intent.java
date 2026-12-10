package com.xdr.insight.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 意图识别：纯关键词打分，无模型参与。
 * 之所以不用模型：意图错了，后面的查询计划就全错，而"查错了什么"在界面上看不出来——
 * 规则打分至少可复核（命中哪些词、得多少分，都能打印出来）。
 * <p>
 * 两条例外规则，都是为了让多轮对话不至于"上一句白说"：
 * 1) 没命中任何关键词时继承上一轮意图（"那这台呢"这种追问不该重新猜）；
 * 2) 命中结果再按角色做一次收敛（管理视角问整改，不该走单机合规链路）。
 */
public final class Intent {

    public static final String OVERVIEW = "OVERVIEW";
    public static final String ASSET = "ASSET";
    public static final String INTRUSION = "INTRUSION";
    public static final String RESPONSE = "RESPONSE";
    public static final String BASELINE = "BASELINE";
    public static final String COMPLIANCE = "COMPLIANCE";
    public static final String POLICY = "POLICY";
    public static final String UNKNOWN = "UNKNOWN";

    /** 关键词 -> 权重。长词权重更高，避免"机器"这类泛词压过"失陷"这类专词 */
    private static final Map<String, String[]> KEYWORDS = new LinkedHashMap<>();

    static {
        KEYWORDS.put(COMPLIANCE, new String[] { "合规", "等保", "测评", "条款", "整改", "不合规", "达标率", "控制项" });
        KEYWORDS.put(BASELINE, new String[] { "基线", "偏差", "篡改", "变更", "快照", "白名单" });
        KEYWORDS.put(RESPONSE, new String[] { "隔离", "处置", "阻断", "回滚", "封禁", "杀掉", "终止", "先做什么" });
        KEYWORDS.put(INTRUSION, new String[] { "失陷", "入侵", "c2", "木马", "病毒", "勒索", "告警", "可疑", "异常",
                "攻击", "横向", "后门", "挖矿", "提权", "外联" });
        KEYWORDS.put(POLICY, new String[] { "策略", "下发", "生效", "配置项", "usb 管控", "usb管控" });
        KEYWORDS.put(ASSET, new String[] { "终端", "资产", "机器", "主机", "在线", "离线", "进程", "端口", "软件", "补丁" });
        KEYWORDS.put(OVERVIEW, new String[] { "本周", "趋势", "整体", "概览", "多少台", "排名", "部门", "投入", "产出",
                "汇报", "预算", "人力", "工作量", "决策" });
    }

    /** 追问信号：出现这些词且没命中关键词时，视为"接着上一轮说" */
    private static final String[] FOLLOW_UP_WORDS = {
            "那", "呢", "它", "这台", "这个", "该", "另一", "还有", "为什么", "怎么", "怎么办",
            "具体", "继续", "然后", "再说", "详细", "同上", "一样"
    };

    private Intent() {
    }

    public static Result detect(String text) {
        return detect(text, null);
    }

    public static Result detect(String text, String lastIntent) {
        if (text == null || text.isBlank()) {
            return new Result(UNKNOWN, null, 0, false);
        }
        String q = text.toLowerCase();
        String best = UNKNOWN;
        String bestWord = null;
        int bestScore = 0;

        for (Map.Entry<String, String[]> e : KEYWORDS.entrySet()) {
            int score = 0;
            String hit = null;
            for (String w : e.getValue()) {
                if (q.contains(w)) {
                    score++;
                    if (hit == null) {
                        hit = w;
                    }
                }
            }
            if (score > 3) {
                score = 3;
            }
            if (score > bestScore) {
                bestScore = score;
                best = e.getKey();
                bestWord = hit;
            }
        }

        if (bestScore > 0) {
            return new Result(best, bestWord, bestScore, false);
        }

        // 没命中：只有"看起来像追问"才继承，避免一句全新的话题被上一轮带偏
        if (lastIntent != null && !lastIntent.isBlank() && !UNKNOWN.equals(lastIntent) && looksLikeFollowUp(q)) {
            return new Result(lastIntent, "上下文继承", 1, true);
        }
        return new Result(UNKNOWN, null, 0, false);
    }

    private static boolean looksLikeFollowUp(String q) {
        if (q.length() > 30) {
            return false;
        }
        for (String w : FOLLOW_UP_WORDS) {
            if (q.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 角色收敛：同一个词在不同视角下落到不同回答框架。
     * 只做"换框架"，不改变事实来源 —— 查的还是同一批只读接口。
     */
    public static String forRole(String intent, String roleId) {
        if (roleId == null) {
            return intent;
        }
        return switch (roleId) {
            case "overview" -> switch (intent) {
                case COMPLIANCE, BASELINE, POLICY -> OVERVIEW;
                default -> intent;
            };
            case "governance" -> switch (intent) {
                case BASELINE, POLICY -> COMPLIANCE;
                case UNKNOWN -> COMPLIANCE;
                default -> intent;
            };
            case "threat" -> switch (intent) {
                case RESPONSE -> INTRUSION;
                case UNKNOWN -> INTRUSION;
                default -> intent;
            };
            case "response" -> switch (intent) {
                case INTRUSION -> RESPONSE;
                case UNKNOWN -> RESPONSE;
                default -> intent;
            };
            case "compliance" -> UNKNOWN.equals(intent) ? BASELINE : intent;
            default -> intent;
        };
    }

    /** 意图 + 命中的关键词，用来在回答里自证"我为什么这么理解"；inherited 表示来自上一轮 */
    public record Result(String intent, String keyword, int score, boolean inherited) {
    }
}
