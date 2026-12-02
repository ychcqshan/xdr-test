package com.xdr.auth.dto;

import lombok.Data;

@Data
public class AgentRegisterRequest {
    private String agentId;      // Agent 首次生成并持久化，注册时上报
    private String hostname;
    private String osType;       // WINDOWS / KYLIN / UOS / EULER
    private String cpuArch;      // x86_64 / ARM64 / LoongArch
    private String macAddress;
    private String agentVersion;
}
