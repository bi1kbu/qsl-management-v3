package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class V2ServerTimeTest {
    @Test
    void usesTheConfirmedSourceZoneRatherThanTheCurrentServerZone() {
        String raw = "2026-10-01 12:00:00";

        var beijing = V2ServerTime.convert(raw, ZoneId.of("Asia/Shanghai"));
        var utc = V2ServerTime.convert(raw, ZoneOffset.UTC);

        assertThat(beijing).isEqualTo(new V2ServerTime.Conversion(raw,
            Instant.parse("2026-10-01T04:00:00Z"), null));
        assertThat(utc).isEqualTo(new V2ServerTime.Conversion(raw,
            Instant.parse("2026-10-01T12:00:00Z"), null));
    }

    @Test
    void refusesToGuessTheSourceZone() {
        assertThat(V2ServerTime.convert("2026-10-01 12:00:00", null))
            .isEqualTo(new V2ServerTime.Conversion("2026-10-01 12:00:00", null,
                V2ServerTime.Problem.SOURCE_ZONE_REQUIRED));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void keepsMissingHistoricalTimesUnknown(String raw) {
        assertThat(V2ServerTime.convert(raw, null))
            .isEqualTo(new V2ServerTime.Conversion(raw, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-02-29 12:00:00", "2026-04-31 12:00:00", "2026-10-01 24:00:00",
        "2026-10-01", "2026-10-01T12:00:00Z", "0000-01-01 12:00:00", "未知"})
    void reportsBadLocalTextWithoutReplacingOrNormalizingIt(String raw) {
        assertThat(V2ServerTime.convert(raw, ZoneOffset.UTC))
            .isEqualTo(new V2ServerTime.Conversion(raw, null, V2ServerTime.Problem.INVALID_TIME));
    }

    @Test
    void doesNotMoveASpringClockGapToAnotherTime() {
        String raw = "2026-03-08 02:30:00";

        assertThat(V2ServerTime.convert(raw, ZoneId.of("America/New_York")))
            .isEqualTo(new V2ServerTime.Conversion(raw, null, V2ServerTime.Problem.NONEXISTENT_LOCAL_TIME));
    }

    @Test
    void doesNotChooseAnOffsetForAnAmbiguousAutumnTime() {
        String raw = "2026-11-01 01:30:00";

        assertThat(V2ServerTime.convert(raw, ZoneId.of("America/New_York")))
            .isEqualTo(new V2ServerTime.Conversion(raw, null, V2ServerTime.Problem.AMBIGUOUS_LOCAL_TIME));
    }

    @Test
    void appliesTheActualHistoricalOffsetOfAConfirmedZone() {
        assertThat(V2ServerTime.convert("2026-07-01 12:00:00", ZoneId.of("America/New_York")).instant())
            .isEqualTo(Instant.parse("2026-07-01T16:00:00Z"));
        assertThat(V2ServerTime.convert("2026-12-01 12:00:00", ZoneId.of("America/New_York")).instant())
            .isEqualTo(Instant.parse("2026-12-01T17:00:00Z"));
    }
}
