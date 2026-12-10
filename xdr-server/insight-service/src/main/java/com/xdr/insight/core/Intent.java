package com.xdr.insight.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 意图识别：纯关键词打分，无模型参与。
 * 之所以不用模型：意图错了，后面的查询计划就全错，而"查错了什么"在界面上看不出来——
 * 规则打分至少可复核（命中哪些词、得多少分，都能打印出来）。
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
        KEYWORDS.put(COMPLIANCE, new String[] { "合规", "等保", "测评", "条款", "整改", "不合规" });
        KEYWORDS.put(BASELINE, new String[] { "基线", "偏差", "篡改", "变更", "快照", "白名单" });
        KEYWORDS.put(RESPONSE, new String[] { "隔离", "处置", "阻断", "回滚", "封禁", "杀掉", "终止", "先做什么" });
        KEYWORDS.put(INTRUSION, new String[] { "失陷", "入侵", "c2", "木马", "病毒", "勒索", "告警", "可疑", "异常",
                "攻击", "横向", "后门", "挖矿", "提权", "外联" });
        KEYWORDS.put(POLICY, new String[] { "策略", "下发", "生效", "配置项", "usb 管控" });
        KEYWORDS.put(ASSET, new String[] { "终端", "资产", "机器", "主机", "在线", "离线", "进程", "端口", "软件", "补丁" });
        KEYWORDS.put(OVERVIEW, new String[] { "本周", "趋势", "整体", "概览", "多少台", "排名", "部门", "投入", "汇报" });
    }

    private Intent() {
    }

    /**
     * 返回 {intent, matchedKeyword, score}。
     * 打分规则：命中一个词 +1，同时命中同组多个词每组最多计 3 分；平局取 KEYWORDS 中靠前（专指度更高）的组。
     */
    public static Result detect(String text) {
        if (text == null || text.isBlank()) {
            return new Result(UNKNOWN, null, 0);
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
        return new Result(bestScore == 0 ? UNKNOWN : best, bestWord, bestScore);
    }

    /** 意图 + 命中的关键词，用来在回答里自证"我为什么这么理解" */
    public record Result(String intent, String keyword, int score) {
    }
}
