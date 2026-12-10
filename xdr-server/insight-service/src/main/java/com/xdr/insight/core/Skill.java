package com.xdr.insight.core;

import lombok.Getter;

/**
 * Skill = 一次只读查询的声明。manifest 里只有 query_ref，实现方拼不出 SQL（设计文档 11.3 第 1 条）。
 */
@Getter
public class Skill {

    private final String id;
    private final String name;
    private final String desc;
    /** read / confirm / deny。本轮全部是 read —— 只读查询，不产生副作用 */
    private final String permission;
    private final String dataSource;
    private final String queryRef;
    private final boolean defaultEnabled;

    public Skill(String id, String name, String desc, String permission, String dataSource, String queryRef,
            boolean defaultEnabled) {
        this.id = id;
        this.name = name;
        this.desc = desc;
        this.permission = permission;
        this.dataSource = dataSource;
        this.queryRef = queryRef;
        this.defaultEnabled = defaultEnabled;
    }
}
