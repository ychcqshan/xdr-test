package com.xdr.threat.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("`alert`")
public class Alert extends BaseEntity {
    private String agentId;
    private String level; // CRITICAL / HIGH / MEDIUM / LOW
    private String status; // NEW / ACKNOWLEDGED / RESOLVED / IGNORED
    private String threatType; // RANSOMWARE / LATERAL_MOVEMENT / FILELESS / BASELINE_VIOLATION
    private String title;
    private String description;
    private String rawEvent; // JSON
    private String attackChainId;
    private Integer priority;
    private LocalDateTime resolvedAt;
    private String resolvedBy;
    private String resolveComment;
    private String responseStatus; // PENDING / EXECUTED / FAILED / CANCELED
    private String responseAction; // ISOLATE / TERMINATE_PROCESS / DELETE_FILE
    private String unitLevel1;
    private String unitLevel2;
    private String unitLevel3;
    private String unitLevel4;
    private String responsiblePerson;

    /**
     * 受影响终端的 IP。
     *
     * 此前列表把 agent_id 当"受影响端点"展示，运维拿不到可定位的地址；
     * 告警表本身没有 IP 字段，只能在生成告警时从资产快照回填。
     */
    private String ipAddress;
}
