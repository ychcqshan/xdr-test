package com.xdr.auth.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentRegisterResponse {
    private String agentId;
    private String token;
    private String tokenType;
    private long expiresIn;
}
