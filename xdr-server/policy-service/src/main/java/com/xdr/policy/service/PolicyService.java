package com.xdr.policy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xdr.policy.mapper.PolicyMapper;
import com.xdr.policy.model.Policy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

@Service
@RequiredArgsConstructor
public class PolicyService {

    private final PolicyMapper policyMapper;
    private final com.xdr.policy.mapper.ResponseCommandMapper responseCommandMapper;

    /**
     * 获取针对特定Agent生效的策略 (优先级: AGENT > GROUP > GLOBAL)
     */
    public Policy getEffectivePolicy(String agentId, String groupId) {
        // ... (省略现有代码逻辑以便应用)
        return getPolicyLogic(agentId, groupId);
    }

    private Policy getPolicyLogic(String agentId, String groupId) {
        // 1. 检查 Agent 特定策略
        Policy agentPolicy = policyMapper.selectOne(new LambdaQueryWrapper<Policy>()
                .eq(Policy::getScope, "AGENT")
                .eq(Policy::getTargetId, agentId)
                .eq(Policy::getStatus, 1)
                .orderByDesc(Policy::getVersion)
                .last("LIMIT 1"));
        if (agentPolicy != null)
            return agentPolicy;

        // 2. 检查 Group 策略
        if (groupId != null) {
            Policy groupPolicy = policyMapper.selectOne(new LambdaQueryWrapper<Policy>()
                    .eq(Policy::getScope, "GROUP")
                    .eq(Policy::getTargetId, groupId)
                    .eq(Policy::getStatus, 1)
                    .orderByDesc(Policy::getVersion)
                    .last("LIMIT 1"));
            if (groupPolicy != null)
                return groupPolicy;
        }

        // 3. 全局策略
        return policyMapper.selectOne(new LambdaQueryWrapper<Policy>()
                .eq(Policy::getScope, "GLOBAL")
                .eq(Policy::getStatus, 1)
                .orderByDesc(Policy::getVersion)
                .last("LIMIT 1"));
    }

    public List<Policy> listPolicies() {
        return policyMapper.selectList(null);
    }

    /**
     * 带条件的策略列表。
     *
     * <h3>为什么条件要下推到 SQL 而不是前端数组 filter</h3>
     * 前端 filter 只能筛当前这一页（策略页现在甚至是全量加载），
     * 一旦将来分页，筛出来的条数与总数就对不上——"共 12 条，筛出 3 条，但总数还写 12"。
     * 条件放在这里，分页与筛选才是同一套口径。
     *
     * <p>keyword 同时打 name 与 targetId：运维通常只记得"哪台机器"或"策略叫什么"，
     * 想不起它在哪个字段上。
     *
     * @param status 1=启用 0=停用，null 表示不限。用 Integer 而不是 String，
     *               避免前端传 "全部" 之类字面量时被当作有效值。
     */
    public List<Policy> listPolicies(String keyword, String scope, Integer status, String targetId) {
        LambdaQueryWrapper<Policy> query = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            String kw = keyword.trim();
            // 嵌套 and 包住 or：OR 与顶层条件平级会旁路 scope / status
            query.and(w -> w.like(Policy::getName, kw).or().like(Policy::getTargetId, kw));
        }
        if (StringUtils.hasText(scope)) {
            query.eq(Policy::getScope, scope.trim());
        }
        if (StringUtils.hasText(targetId)) {
            query.like(Policy::getTargetId, targetId.trim());
        }
        if (status != null) {
            query.eq(Policy::getStatus, status);
        }
        // 全局 → 分组 → 单机：与生效优先级同向，看列表就知道谁盖谁
        query.orderByAsc(Policy::getScope).orderByDesc(Policy::getUpdatedAt);
        return policyMapper.selectList(query);
    }

    public void savePolicy(Policy policy) {
        if (policy.getId() == null) {
            policy.setVersion(1);
            policyMapper.insert(policy);
        } else {
            Policy existing = policyMapper.selectById(policy.getId());
            policy.setVersion(existing.getVersion() + 1);
            policyMapper.updateById(policy);
        }
    }

    // --- Response Command Methods ---

    public void createCommand(com.xdr.policy.model.ResponseCommand command) {
        command.setStatus("PENDING");
        responseCommandMapper.insert(command);
    }

    public List<com.xdr.policy.model.ResponseCommand> getPendingCommands(String agentId) {
        return responseCommandMapper.selectList(new LambdaQueryWrapper<com.xdr.policy.model.ResponseCommand>()
                .eq(com.xdr.policy.model.ResponseCommand::getAgentId, agentId)
                .eq(com.xdr.policy.model.ResponseCommand::getStatus, "PENDING"));
    }

    public void updateCommandStatus(String commandId, String agentId, String status, String error) {
        com.xdr.policy.model.ResponseCommand command = responseCommandMapper.selectById(commandId);
        if (command == null) {
            throw new com.xdr.common.exception.BusinessException("指令不存在");
        }
        if (agentId != null && !agentId.isBlank()
                && command.getAgentId() != null && !agentId.equals(command.getAgentId())) {
            throw new com.xdr.common.exception.BusinessException(403, "无权更新该指令");
        }
        command.setStatus(status);
        command.setErrorMessage(error);
        responseCommandMapper.updateById(command);
    }
}
