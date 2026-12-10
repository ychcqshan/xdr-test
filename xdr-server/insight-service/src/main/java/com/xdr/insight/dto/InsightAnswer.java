package com.xdr.insight.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 一次回答的完整结构：结论 + 正文 + 依据 + 动作 + 执行过程 */
@Data
public class InsightAnswer {

    /** 一句话结论 */
    private String conclusion;
    /** 置信度 0-100，规则模式下低于 60 会在正文里标注"需人工复核" */
    private int confidence;
    private String intent;
    private String agentRole;
    /** rule / hybrid */
    private String mode;

    private String body;
    private List<Evidence> evidence = new ArrayList<>();
    private List<InsightAction> actions = new ArrayList<>();
    private List<AnswerStep> steps = new ArrayList<>();
    private long durationMs;
}
