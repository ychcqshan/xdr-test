package com.xdr.insight.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/** 会话：绑定一个实体（终端 / 告警 / 基线），仅归属用户可见 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("chat_session")
public class ChatSession extends BaseEntity {

    private String userId;
    private String title;
    /** overview / threat / response / compliance */
    private String agentRole;
    /** AGENT / ALERT / BASELINE / MODULE，空表示未绑定 */
    private String boundType;
    private String boundId;
    private String boundLabel;
    private Integer messageCount;
    private LocalDateTime lastActiveAt;
}
