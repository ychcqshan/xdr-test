package com.xdr.baseline.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 学习期采样项：Agent 每上报一轮快照，就把其中每个比对键累加一次。
 *
 * 学习结束时用 seenCount / baseline.sampleRounds 得到"这玩意多久出现一次"，
 * 高于阈值才写进基线。这样常驻进程进基线、偶发进程被过滤，
 * 比拿资产历史（幂等表）反推可靠得多。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("baseline_sample")
public class BaselineSample extends BaseEntity {
    private String baselineId;
    private String itemKey;      // 比对键原文
    private String itemHash;     // itemKey 的 md5，唯一键用
    private String itemData;     // 该项最近一次上报的原始 JSON
    private Integer seenCount;   // 在多少轮快照中出现过
    private LocalDateTime firstSeen;
    private LocalDateTime lastSeen;
}
