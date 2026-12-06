package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.between;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.TableOrder;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Set;
import org.springframework.data.domain.Sort;
import run.halo.app.extension.ListOptions;

/** QSO search and exact filters with optional, inclusive UTC date boundaries. */
public record QsoQuery(LocalDate from, LocalDate to, String activityId, String band,
                       String mode, String call, String keyword, int page, int size, Sort order, String tag) {
    public QsoQuery(LocalDate from, LocalDate to, String activityId, String band,
                    String mode, String call, String keyword, int page, int size, Sort order) {
        this(from, to, activityId, band, mode, call, keyword, page, size, order, null);
    }

    public QsoQuery {
        if ((from != null && (from.getYear() < 1 || from.getYear() > 9999))
            || (to != null && (to.getYear() < 1 || to.getYear() > 9999))
            || (from != null && to != null && from.isAfter(to))) {
            throw InputText.invalid("须提供有效且起始日不晚于结束日的 UTC 日期范围");
        }
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
        }
        activityId = InputText.optional(activityId, "活动ID", 100);
        band = key(InputText.optional(band, "波段", 20));
        mode = key(InputText.optional(mode, "模式", 40));
        call = CallsignSubject.query(InputText.optional(call, "对方呼号", 64));
        keyword = CallsignSubject.searchTerm(InputText.optional(keyword, "搜索关键词", 253));
        tag = InputText.optional(tag, "标签", 253);
    }

    public static QsoQuery of(String from, String to, String activityId, String band,
                              String mode, String call, int page, int size) {
        return of(from, to, activityId, band, mode, call, null, page, size);
    }

    public static QsoQuery of(String from, String to, String activityId, String band,
                              String mode, String call, String keyword, int page, int size) {
        return new QsoQuery(date(from), date(to), activityId, band, mode, call, keyword, page, size, sort());
    }

    public static QsoQuery page(int page, int size) {
        return new QsoQuery(null, null, null, null, null, null, null, page, size, sort());
    }

    public QsoQuery withTag(String value) {
        return new QsoQuery(from, to, activityId, band, mode, call, keyword, page, size, order, value);
    }

    public QsoQuery ordered(String column, String direction) {
        String field = switch (column == null ? "TIME" : column) {
            case "TIME" -> "occurredAt";
            case "STATION" -> "stationCallSubject";
            case "CALL" -> "callSubject";
            case "MODE" -> "mode";
            case "BAND" -> "band";
            default -> throw InputText.invalid("未知的通联排序列");
        };
        return new QsoQuery(from, to, activityId, band, mode, call, keyword, page, size,
            TableOrder.by(field, TableOrder.direction(direction)), tag);
    }

    ListOptions options(String callsignId, boolean deleted) {
        return options(callsignId, deleted, Set.of());
    }

    ListOptions options(String callsignId, boolean deleted, Set<String> excludedIds) {
        return options(callsignId, deleted, excludedIds, Set.of());
    }

    ListOptions options(String callsignId, boolean deleted, Set<String> excludedIds, Set<String> activityIds) {
        var options = scopeOptions(callsignId, deleted);
        if (!excludedIds.isEmpty()) { options.andQuery(not(in("metadata.name", Set.copyOf(excludedIds)))); }
        if (!activityIds.isEmpty()) { options.andQuery(in("spec.activityId", activityIds)); }
        if (from != null || to != null) {
            options.andQuery(between("qsoDate", from == null ? "0001-01-01" : from.toString(), true,
                to == null ? "9999-12-31" : to.toString(), true));
        }
        if (activityId != null) { options.andQuery(equal("spec.activityId", activityId)); }
        if (band != null) { options.andQuery(equal("band", band)); }
        if (mode != null) { options.andQuery(equal("mode", mode)); }
        if (call != null) { options.andQuery(equal("callSubject", call)); }
        if (keyword != null) {
            options.andQuery(or(contains("callSubject", keyword), contains("mode", keyword), contains("band", keyword)));
        }
        return options.build();
    }

    static ListOptions.ListOptionsBuilder scopeOptions(String callsignId, boolean deleted) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(equal("deleted", Boolean.toString(deleted)));
    }

    static Sort sort() {
        return Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.asc("metadata.name"));
    }

    /** Canonical comparison keys never change the original field or its precision. */
    public static String key(String value) {
        return value == null ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    public static String occurredAt(Qso qso) {
        var fields = qso.getSpec().fields();
        if (fields.qsoDate() == null) { return null; }
        String time = fields.timeOn();
        if (time == null) { return fields.qsoDate().toString(); }
        return fields.qsoDate() + "T" + (time.length() == 5 ? time + ":00" : time);
    }

    private static LocalDate date(String text) {
        if (text == null) { return null; }
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw InputText.invalid("日期须为 YYYY-MM-DD");
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException error) {
            throw InputText.invalid("日期无效");
        }
    }
}
