package com.xdr.insight.core;

import java.util.Map;
import java.util.function.BiFunction;

/**
 * 一个只读取数工具：模型可以自己决定调哪个、带什么参数。
 * <p>
 * {@code skill} 字段把工具挂回 {@link Catalog} 的 7 个 Skill 上 —— 角色白名单与用户开关
 * 都作用于 Skill，所以这里不用再维护第二套权限表：关掉「基线偏差」这个 Skill，
 * 模型手里的 baseline.diff 就一起消失了。
 * <p>
 * {@code executor} 的第二个参数是会话绑定：模型不必（也不应该）知道 agentId 从哪来，
 * 用户绑了哪台就是哪台；没绑又没显式给 id 时，执行器直接返回 failed 而不是猜一台。
 */
public record InsightTool(
        String name,
        String skill,
        String title,
        String description,
        Map<String, Object> parameters,
        BiFunction<Map<String, Object>, Bound, QueryResult> executor) {

    /** OpenAI function calling 的 tools[] 单项 */
    public Map<String, Object> toSpec() {
        return Map.of(
                "type", "function",
                "function", Map.of(
                        "name", name,
                        "description", description,
                        "parameters", parameters));
    }
}
