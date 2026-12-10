package com.xdr.insight.core;

import lombok.Getter;

import java.util.List;

/**
 * 智能体角色 = 同一引擎的多份配置（设计文档 11.2）。
 * 不是多套代码：角色只决定「回答什么问题、能用哪些 Skill、套哪个输出模板」。
 * <p>
 * 角色按「视角」分两层：manage（管理视角，给领导与安全负责人）与 ops（运营视角，给安全运营与运维）。
 * 同一句提问在不同视角下给的答案必须不一样 —— 管理视角给影响面、工作量、决策项与汇报口径；
 * 运营视角给现象定位、复核入口、操作顺序与回滚。否则「切角色」就只是个装饰。
 * <p>
 * 判断与处置刻意拆成两个角色：分析角色只出判断，处置角色只在判断成立后编顺序。
 * 合成一个角色的话，它为了"闭环"会天然倾向给出处置动作，责任边界会糊掉。
 */
@Getter
public class AgentRole {

    public static final String PERSPECTIVE_MANAGE = "manage";
    public static final String PERSPECTIVE_OPS = "ops";

    private final String id;
    private final String name;
    /** manage / ops */
    private final String perspective;
    /** 这个角色是给谁看的 */
    private final String audience;
    private final String tagline;
    private final String scope;
    private final String forbidden;
    private final List<String> skills;
    private final List<String> suggestions;

    public AgentRole(String id, String name, String perspective, String audience, String tagline, String scope,
            String forbidden, List<String> skills, List<String> suggestions) {
        this.id = id;
        this.name = name;
        this.perspective = perspective;
        this.audience = audience;
        this.tagline = tagline;
        this.scope = scope;
        this.forbidden = forbidden;
        this.skills = skills;
        this.suggestions = suggestions;
    }

    public boolean isManage() {
        return PERSPECTIVE_MANAGE.equals(perspective);
    }
}
