package com.xdr.baseline.model;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("baseline")
public class Baseline extends BaseEntity {
    private String agentId;
    private String type; // PROCESS/PORT/USB/LOGIN/SOFTWARE
    private String status; // LEARNING/PENDING_REVIEW/ACTIVE/INACTIVE
    private Integer version;
    private LocalDateTime learningStart;
    private LocalDateTime learningEnd;
    private Integer learningDurationHours;
    private String unitLevel1;
    private String unitLevel2;
    private String unitLevel3;
    private String unitLevel4;
    private String responsiblePerson;

    /** 学习期已收到的快照轮次，用于算每个项的出现在几成轮次里 */
    private Integer sampleRounds;

    /**
     * 作用域：LOCAL（单台终端自学习） / GLOBAL（全网模板）
     *
     * 不入库：模板与本地用 agentId 区分（模板固定为 __GLOBAL__），
     * 这样不需要给线上库加列，升级时不用先跑 ALTER。
     */
    @TableField(exist = false)
    private String scope;
}
