package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.InputText;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/** Exact event filters and an inclusive range of UTC audit dates. */
public record AuditQuery(LocalDate from, LocalDate to, String callsignId, String actor,
                         String resource, String action, String objectId, int page, int size, String keyword) {
    public AuditQuery {
        if (from == null || to == null || from.getYear() < 0 || to.getYear() > 9999 || from.isAfter(to)) {
            throw InputText.invalid("须提供有效且起始日不晚于结束日的 UTC 日期范围");
        }
        validatePage(page, size);
        callsignId = InputText.optional(callsignId, "实例 ID", 253);
        actor = InputText.optional(actor, "操作者用户名", 253);
        resource = InputText.optional(resource, "对象类型", 100);
        action = InputText.optional(action, "动作", 100);
        objectId = InputText.optional(objectId, "对象 ID", 253);
        keyword = InputText.optional(keyword, "搜索词", 253);
        if (keyword != null) { keyword = keyword.toLowerCase(Locale.ROOT); }
    }

    public static AuditQuery of(String from, String to, String callsignId, String actor,
                                String resource, String action, String objectId, int page, int size) {
        return of(from, to, callsignId, actor, resource, action, objectId, page, size, null);
    }

    public static AuditQuery of(String from, String to, String callsignId, String actor,
                                String resource, String action, String objectId, int page, int size, String keyword) {
        return new AuditQuery(date(from), date(to), callsignId, actor, resource, action, objectId, page, size, keyword);
    }

    static LocalDate date(String text) {
        try {
            if (text == null || !text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw InputText.invalid("日期须为 YYYY-MM-DD");
            }
            return LocalDate.parse(text);
        } catch (DateTimeParseException error) {
            throw InputText.invalid("日期无效");
        }
    }

    static void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
    }

    boolean matches(AuditEvent event, String scope) {
        var date = AuditWriter.dayOf(event.occurredAt());
        return !date.isBefore(from) && !date.isAfter(to)
            && (scope == null || scope.equals(event.callsignId()))
            && (actor == null || actor.equals(event.actor()))
            && (resource == null || resource.equals(event.resource()))
            && (action == null || action.equals(event.action()))
            && (objectId == null || objectId.equals(event.objectId()))
            && (keyword == null || containsKeyword(event.actor()) || containsKeyword(event.resource())
                || containsKeyword(event.action()) || containsKeyword(event.objectId()));
    }

    private boolean containsKeyword(String value) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(keyword);
    }
}
