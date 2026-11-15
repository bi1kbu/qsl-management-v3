package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.InputText;

/** The loaded scope stays fixed while actor/resource/action filters may change in the browser. */
public record AuditViewQuery(AuditQuery filters, String fixedResource, String fixedObjectId, Order order) {
    public enum Order { ASC, DESC }

    public AuditViewQuery {
        fixedResource = InputText.optional(fixedResource, "固定资源类型", 100);
        fixedObjectId = InputText.optional(fixedObjectId, "固定对象编号", 253);
        if ((fixedResource == null) != (fixedObjectId == null)) {
            throw InputText.invalid("固定对象须同时提供资源类型和对象编号");
        }
    }

    public static Order order(String text) {
        if (text == null) { return Order.DESC; }
        return switch (text) {
            case "ASC" -> Order.ASC;
            case "DESC" -> Order.DESC;
            default -> throw InputText.invalid("审计排序须为 ASC 或 DESC");
        };
    }

    AuditQuery scope() {
        return new AuditQuery(filters.from(), filters.to(), filters.callsignId(), null,
            fixedResource, null, fixedObjectId, 1, 100, null);
    }
}
