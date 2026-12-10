package com.xdr.insight.core;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 一次预置查询的结果。状态三态是刻意的（设计文档 11.3 第 4 条）：
 * "查到了但为 0 条"和"调用失败"必须区分，否则 Win7 上 USB 恒空会被写成"很干净"。
 */
@Data
public class QueryResult {

    /** ok / empty / failed */
    private String status;
    private String queryRef;
    private String source;
    private int hits;
    private long costMs;
    /** 给证据卡的一句话摘要 */
    private String summary;
    /** 原始数据，供装配正文使用 */
    private Object data;

    public static QueryResult ok(String queryRef, String source, int hits, long costMs, String summary, Object data) {
        QueryResult r = new QueryResult();
        r.status = hits > 0 ? "ok" : "empty";
        r.queryRef = queryRef;
        r.source = source;
        r.hits = hits;
        r.costMs = costMs;
        r.summary = summary;
        r.data = data;
        return r;
    }

    public static QueryResult failed(String queryRef, String source, long costMs, String summary) {
        QueryResult r = new QueryResult();
        r.status = "failed";
        r.queryRef = queryRef;
        r.source = source;
        r.hits = 0;
        r.costMs = costMs;
        r.summary = summary;
        return r;
    }

    public boolean usable() {
        return "ok".equals(status) || "empty".equals(status);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> asMap() {
        return data instanceof Map ? (Map<String, Object>) data : Map.of();
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> asList() {
        return data instanceof List ? (List<Map<String, Object>>) data : List.of();
    }
}
