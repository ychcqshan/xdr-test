package com.xdr.baseline.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 一次基线比对的结果记录。
 * Agent 每次上报快照并完成比对后写入，用于偏差趋势与真实统计。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("baseline_diff")
public class BaselineDiff extends BaseEntity {

    private String agentId;

    /** 本次比对所用的基线记录 ID */
    private String baselineId;

    private String type;

    private Integer addedCount;

    private Integer removedCount;

    private Integer modifiedCount;

    private Integer totalDiff;

    /** 差异明细 JSON：{added:[],removed:[],modified:[]} */
    private String detail;

    /** Agent 采集时间，缺省取入库时间 */
    private LocalDateTime collectedAt;
}
