package com.bi1kbu.qsl.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import run.halo.app.extension.Unstructured;

/** Converts old card face values using their identified writing path, never the current server zone. */
public final class V2EyeballTime {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter MINUTES = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);

    private V2EyeballTime() { }

    public enum Basis { SERVER_UTC, BROWSER_LOCAL }
    public enum Problem {
        INVALID_DATE, INVALID_TIME, SOURCE_ZONE_REQUIRED, LOCAL_DATE_REQUIRES_TIME,
        LOCAL_TIME_REQUIRES_DATE, NONEXISTENT_LOCAL_TIME, AMBIGUOUS_LOCAL_TIME, UTC_DATE_OUT_OF_RANGE
    }

    /** Original strings and the chosen zone are retained for the migration preview and reconciliation. */
    public record Result(String originalDate, String originalTime, Basis basis, String sourceZone,
                         String utcDate, String utcTime, Problem problem) { }

    /** Immutable preview input/output: resuming must use this zone, not the continuing user's browser. */
    public record Plan(String sourceName, String browserTimeZone, Result time) { }

    public static Plan inspect(Unstructured card, String browserTimeZone) {
        ZoneId browserZone;
        try {
            if (browserTimeZone == null || browserTimeZone.isBlank()) {
                throw new DateTimeException("missing");
            }
            browserZone = ZoneId.of(browserTimeZone);
        } catch (DateTimeException error) {
            throw invalid("/browserTimeZone", "INVALID_BROWSER_ZONE");
        }
        JsonNode raw = JSON.valueToTree(card.getData());
        String name = text(raw, "/metadata/name");
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))
            || !"CardRecord".equals(text(raw, "/kind")) || name == null || name.isBlank()) {
            throw invalid("/metadata", "SOURCE_IDENTITY_MISMATCH");
        }
        if (!"EYEBALL".equals(text(raw, "/spec/cardType"))) {
            throw invalid("/spec/cardType", "EYEBALL_CARD_REQUIRED");
        }
        String date = text(raw, "/spec/cardDate");
        String time = text(raw, "/spec/cardTime");
        Basis basis = Basis.BROWSER_LOCAL;
        if ("ONLINE_EYEBALL".equals(text(raw, "/spec/sceneType"))
            && serverCreationRemark(text(raw, "/spec/businessRemarks"))) {
            String created = text(raw, "/metadata/creationTimestamp");
            if (created != null) {
                Instant instant;
                try { instant = Instant.parse(created); }
                catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
                var utc = convert(date, time, Basis.SERVER_UTC, null);
                var createdUtc = instant.atOffset(ZoneOffset.UTC);
                // The old remark is editable. Do not infer UTC solely from its text or the scene:
                // require the current face value to agree with the actual UTC creation minute too.
                // The server generated single values, so a matching range start is not evidence.
                if (time != null && !time.contains("-") && utc.problem() == null
                    && createdUtc.toLocalDate().toString().equals(utc.utcDate())
                    && utc.utcTime() != null && createdUtc.format(MINUTES).equals(utc.utcTime())) {
                    basis = Basis.SERVER_UTC;
                }
            }
        }
        return new Plan(name, browserZone.getId(), convert(date, time, basis, browserZone));
    }

    public static Result convert(String originalDate, String originalTime, Basis basis, ZoneId browserZone) {
        if (basis == null) { throw new IllegalArgumentException("An identified card time basis is required"); }
        var zone = basis == Basis.SERVER_UTC ? ZoneOffset.UTC : browserZone;
        var source = new Source(originalDate, originalTime, basis, zone);
        LocalDate date = null;
        LocalTime time = null;
        boolean seconds = false;
        if (originalDate != null && !originalDate.isBlank()) {
            String value = originalDate.trim();
            try {
                if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) { return source.problem(Problem.INVALID_DATE); }
                date = LocalDate.parse(value);
                if (date.getYear() < 1) { return source.problem(Problem.INVALID_DATE); }
            } catch (DateTimeException error) { return source.problem(Problem.INVALID_DATE); }
        }
        if (originalTime != null && !originalTime.isBlank()) {
            String value = originalTime.trim();
            String rangeEnd = null;
            if (value.contains("-")) {
                // Only explicit minute ranges are known; the end validates the text, not the start date.
                if (!value.matches("(?:[0-9]{4}-[0-9]{4}|[0-9]{2}:[0-9]{2}-[0-9]{2}:[0-9]{2})")) {
                    return source.problem(Problem.INVALID_TIME);
                }
                int separator = value.indexOf('-');
                rangeEnd = value.substring(separator + 1).replace(":", "");
                value = value.substring(0, separator);
            }
            if (!value.matches("(?:[0-9]{4}(?:[0-9]{2})?|[0-9]{2}:[0-9]{2}(?::[0-9]{2})?)")) {
                return source.problem(Problem.INVALID_TIME);
            }
            value = value.replace(":", "");
            seconds = value.length() == 6;
            try {
                time = parseClock(value);
                if (rangeEnd != null) { parseClock(rangeEnd); }
            } catch (DateTimeException error) { return source.problem(Problem.INVALID_TIME); }
        }
        if (date == null && time == null) { return source.success(null, null); }
        if (zone == null) { return source.problem(Problem.SOURCE_ZONE_REQUIRED); }
        var rules = zone.getRules();
        if (time == null) {
            // A civil date is not an instant: a nonzero offset can put parts of it on two UTC days.
            if (!rules.isFixedOffset() || !rules.getOffset(java.time.Instant.EPOCH).equals(ZoneOffset.UTC)) {
                return source.problem(Problem.LOCAL_DATE_REQUIRES_TIME);
            }
        } else if (date == null) {
            if (!rules.isFixedOffset()) { return source.problem(Problem.LOCAL_TIME_REQUIRES_DATE); }
            time = time.minusSeconds(rules.getOffset(java.time.Instant.EPOCH).getTotalSeconds());
        } else {
            var local = date.atTime(time);
            var offsets = rules.getValidOffsets(local);
            if (offsets.isEmpty()) { return source.problem(Problem.NONEXISTENT_LOCAL_TIME); }
            if (offsets.size() > 1) { return source.problem(Problem.AMBIGUOUS_LOCAL_TIME); }
            var utc = local.minusSeconds(offsets.getFirst().getTotalSeconds());
            date = utc.toLocalDate();
            time = utc.toLocalTime();
            if (date.getYear() < 1 || date.getYear() > 9999) { return source.problem(Problem.UTC_DATE_OUT_OF_RANGE); }
        }
        return source.success(date == null ? null : date.toString(), time == null ? null
            : time.format(seconds || time.getSecond() != 0 ? SECONDS : MINUTES));
    }

    private static LocalTime parseClock(String value) {
        return LocalTime.of(Integer.parseInt(value.substring(0, 2)), Integer.parseInt(value.substring(2, 4)),
            value.length() == 6 ? Integer.parseInt(value.substring(4, 6)) : 0);
    }

    private record Source(String date, String time, Basis basis, ZoneId zone) {
        Result problem(Problem value) { return result(null, null, value); }
        Result success(String utcDate, String utcTime) { return result(utcDate, utcTime, null); }
        private Result result(String utcDate, String utcTime, Problem problem) {
            return new Result(date, time, basis, zone == null ? null : zone.getId(), utcDate, utcTime, problem);
        }
    }

    private static boolean serverCreationRemark(String value) {
        if (value == null) { return false; }
        String requestPrefix = "换卡申请审核通过后手动创建。申请编号：";
        if (value.startsWith(requestPrefix) && !value.substring(requestPrefix.length()).split("；", 2)[0].isBlank()) {
            return true;
        }
        if (value.matches("未匹配线上换卡收卡记录创建。收卡编号：R[0-9]+-[0-9]{8}")) { return true; }
        return value.equals("BH6SYX卡片广场导入") || value.startsWith("BH6SYX卡片广场导入；状态：")
            || value.equals("手工文本导入导入") || value.startsWith("手工文本导入导入；状态：");
    }

    private static String text(JsonNode value, String path) {
        var field = value.at(path);
        if (field.isNull() || field.isMissingNode()) { return null; }
        if (!field.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return field.textValue();
    }

    private static IllegalArgumentException invalid(String path, String code) {
        return new IllegalArgumentException("2.3.35 card time requires review: " + path + " (" + code + ")");
    }
}
