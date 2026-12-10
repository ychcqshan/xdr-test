package com.xdr.insight.dto;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** 消息视图：把 payload 拆平，前端不必二次解析 */
@Data
public class MessageView {

    private String id;
    private String role;
    private String agentRole;
    private String content;
    private String answer;
    private String intent;
    private String mode;
    private Integer durationMs;
    private String createdAt;

    private Integer confidence;
    private List<Map<String, Object>> evidence;
    private List<Map<String, Object>> actions;
    private List<Map<String, Object>> steps;
}
