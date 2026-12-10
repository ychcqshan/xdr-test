package com.xdr.insight.core;

/** 会话绑定的实体：决定"这台机器"指谁。空绑定时不猜测，直接说明缺上下文。 */
public record Bound(String type, String id, String label) {

    public static Bound none() {
        return new Bound(null, null, null);
    }

    public boolean isAgent() {
        return "AGENT".equalsIgnoreCase(type) && id != null && !id.isBlank();
    }

    public boolean present() {
        return id != null && !id.isBlank();
    }

    public String display() {
        if (!present()) {
            return "未绑定实体";
        }
        return (label == null || label.isBlank()) ? id : label;
    }
}
