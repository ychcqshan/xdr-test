package com.xdr.insight.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 会话更新请求：只更新非空字段（标题重命名 / 切角色 / 换绑定实体） */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SessionUpdateRequest {

    private String title;
    private String agentRole;
    private String boundType;
    private String boundId;
    private String boundLabel;
}
