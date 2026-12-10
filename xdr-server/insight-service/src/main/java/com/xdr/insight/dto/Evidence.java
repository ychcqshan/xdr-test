package com.xdr.insight.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一条依据。设计文档 11.3 第 3 条要求每条输出都带 provenance，
 * 这里把"哪个服务、哪个查询、什么时候执行的"直接放进结构，前端才能点开核对。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Evidence {

    /** ok = 取到数据；empty = 查到了但没有；failed = 调用失败/超时；denied = 无权 */
    private String status;
    private String title;
    private String source;
    private String queryRef;
    private String detail;
    private Integer hits;
    private String drilldown;
    private String time;

    public static Evidence ok(String title, String source, String queryRef, String detail, int hits, String drilldown) {
        return new Evidence("ok", title, source, queryRef, detail, hits, drilldown, now());
    }

    public static Evidence empty(String title, String source, String queryRef, String detail) {
        return new Evidence("empty", title, source, queryRef, detail, 0, null, now());
    }

    public static Evidence failed(String title, String source, String queryRef, String detail) {
        return new Evidence("failed", title, source, queryRef, detail, 0, null, now());
    }

    private static String now() {
        return java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
    }
}
