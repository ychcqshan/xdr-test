package com.xdr.insight.dto;

import lombok.Data;

/** 提问体：content 必填；role 为空时沿用会话当前角色 */
@Data
public class AskRequest {

    private String content;
    private String role;
    /**
     * auto（默认，模型可取数）/ rule（强制规则引擎，排障与对比用）。
     * 给个开关是因为模型侧出问题时要能一键退回到确定性链路，而不是靠改配置。
     */
    private String mode;
    /** 可选：本轮回填绑定实体，便于"这个问题问的是哪台机器" */
    private String boundType;
    private String boundId;
    private String boundLabel;
}
