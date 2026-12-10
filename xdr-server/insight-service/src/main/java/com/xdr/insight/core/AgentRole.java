package com.xdr.insight.core;

import lombok.Getter;

import java.util.List;

/**
 * 四个智能体角色 = 同一引擎的四份配置（设计文档 11.2）。
 * 不是四套代码：角色只决定「回答什么问题、能用哪些 Skill、套哪个输出模板」。
 * <p>
 * 判断与处置刻意拆成两个角色：分析角色只出判断，处置角色只在判断成立后编顺序。
 * 合成一个角色的话，它为了"闭环"会天然倾向给出处置动作，责任边界会糊掉。
 */
@Getter
public class AgentRole {

    private final String id;
    private final String name;
    private final String tagline;
    private final String scope;
    private final String forbidden;
    private final List<String> skills;
    private final List<String> suggestions;

    public AgentRole(String id, String name, String tagline, String scope, String forbidden,
            List<String> skills, List<String> suggestions) {
        this.id = id;
        this.name = name;
        this.tagline = tagline;
        this.scope = scope;
        this.forbidden = forbidden;
        this.skills = skills;
        this.suggestions = suggestions;
    }
}
