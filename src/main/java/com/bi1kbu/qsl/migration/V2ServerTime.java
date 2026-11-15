package com.bi1kbu.qsl.migration;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;

/** Converts 2.3.35's server-local text only after the operator identifies its source zone. */
public final class V2ServerTime {
    private static final DateTimeFormatter FORMAT = DateTimeFormatter
        .ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    private V2ServerTime() { }

    public static Conversion convert(String raw, ZoneId confirmedZone) {
        if (raw == null || raw.isBlank()) { return new Conversion(raw, null, null); }
        LocalDateTime local;
        try {
            local = LocalDateTime.parse(raw, FORMAT);
            if (local.getYear() < 1) { return new Conversion(raw, null, Problem.INVALID_TIME); }
        } catch (DateTimeParseException error) {
            return new Conversion(raw, null, Problem.INVALID_TIME);
        }
        if (confirmedZone == null) { return new Conversion(raw, null, Problem.SOURCE_ZONE_REQUIRED); }
        var offsets = confirmedZone.getRules().getValidOffsets(local);
        if (offsets.isEmpty()) { return new Conversion(raw, null, Problem.NONEXISTENT_LOCAL_TIME); }
        if (offsets.size() > 1) { return new Conversion(raw, null, Problem.AMBIGUOUS_LOCAL_TIME); }
        return new Conversion(raw, local.toInstant(offsets.getFirst()), null);
    }

    public enum Problem { INVALID_TIME, SOURCE_ZONE_REQUIRED, NONEXISTENT_LOCAL_TIME, AMBIGUOUS_LOCAL_TIME }

    /** The raw value stays available for reconciliation, including unknown or invalid values. */
    public record Conversion(String raw, Instant instant, Problem problem) { }
}
