package com.bi1kbu.qsl.received;

import static run.halo.app.extension.index.query.Queries.between;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.InputText;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import org.springframework.data.domain.Sort;
import run.halo.app.extension.ListOptions;

/** Physical-item keyword search and exact filters with inclusive UTC civil-date boundaries. */
public record ReceivedQuery(ReceivedItem.Kind kind, Long sequence, String call, LocalDate from,
                            LocalDate to, String keyword, int page, int size) {
    public ReceivedQuery {
        if (page < 1 || size < 1 || size > 100) {
            throw InputText.invalid("页码须大于0，每页条数须为1–100");
        }
        if ((from != null && (from.getYear() < 1 || from.getYear() > 9999))
            || (to != null && (to.getYear() < 1 || to.getYear() > 9999))
            || (from != null && to != null && from.isAfter(to))) {
            throw InputText.invalid("须提供有效且起始日不晚于结束日的 UTC 收到日期范围");
        }
        if (sequence != null && sequence < 1) { throw InputText.invalid("实物编号无效"); }
        call = InputText.optional(call, "对方完整呼号", 64);
        if (call != null) { call = call.toUpperCase(Locale.ROOT); }
        keyword = InputText.optional(keyword, "搜索关键词", 253);
        if (keyword != null) { keyword = keyword.toUpperCase(Locale.ROOT); }
    }

    public static ReceivedQuery of(ReceivedItem.Kind kind, String number, String call,
                                   String from, String to, String keyword, int page, int size) {
        return new ReceivedQuery(kind, sequence(number), call, date(from), date(to), keyword, page, size);
    }

    ListOptions options(String callsignId, boolean deleted) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(equal("softDeleted", Boolean.toString(deleted)));
        if (kind != null) { options.andQuery(equal("spec.fields.kind", kind.name())); }
        if (sequence != null) { options.andQuery(equal("spec.sequence", sequence.toString())); }
        if (call != null) { options.andQuery(equal("spec.fields.call", call)); }
        if (from != null || to != null) {
            options.andQuery(between("spec.fields.receivedDate", from == null ? "0001-01-01" : from.toString(), true,
                to == null ? "9999-12-31" : to.toString(), true));
        }
        if (keyword != null) {
            options.andQuery(or(contains("displayNumber", keyword), contains("spec.fields.call", keyword)));
        }
        return options.build();
    }

    static Sort sort() { return Sort.by(Sort.Order.desc("spec.sequence")); }

    private static Long sequence(String number) {
        String text = InputText.optional(number, "实物编号", 21);
        if (text == null) { return null; }
        if (!text.matches("R-[0-9]{6,19}")) { throw InputText.invalid("实物编号须使用 R-000001 格式"); }
        try {
            long value = Long.parseLong(text.substring(2));
            if (value < 1 || !ReceivedItem.number(value).equals(text)) { throw new NumberFormatException(); }
            return value;
        } catch (NumberFormatException error) {
            throw InputText.invalid("实物编号无效");
        }
    }

    private static LocalDate date(String raw) {
        String text = InputText.optional(raw, "UTC收到日期", 10);
        if (text == null) { return null; }
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw InputText.invalid("收到日期须为 YYYY-MM-DD");
        }
        try { return LocalDate.parse(text); }
        catch (DateTimeParseException error) { throw InputText.invalid("UTC收到日期无效"); }
    }
}
