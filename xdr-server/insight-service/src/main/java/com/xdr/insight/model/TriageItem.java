package com.xdr.insight.model;

import lombok.Data;

import java.time.LocalDateTime;

/** 主动研判队列中的一条。字段与 insight-triage.sql 的 triage_item 对应。 */
@Data
public class TriageItem {

    private String id;
    private String agentId;
    private String hostName;
    private String unitLevel1;
    private String unitLevel2;
    private String unitLevel3;
    private String unitLevel4;

    private String subjectType;
    private String subjectRef;
    private String subjectTitle;

    private int priorityScore;
    private String priorityBasis;
    private String riskLevel;

    private String verdict;
    private String verdictLabel;
    private Integer confidence;
    private String confidenceBasis;
    private String conclusion;
    private String evidenceChain;
    private String hypotheses;
    private String actions;

    private String triageStatus;
    private String disposition;
    private String dispositionBy;
    private String dispositionNote;
    private LocalDateTime dispositionAt;

    private String triageRule;
    private String llmModel;
    private Long durationMs;
    private String errorMsg;
    private LocalDateTime triagedAt;

    private int deleted;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
