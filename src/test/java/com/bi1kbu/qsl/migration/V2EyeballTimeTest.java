package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class V2EyeballTimeTest {
    @Test
    void browserLocalCardCrossesIntoPreviousUtcDayAndKeepsOriginalText() {
        var result = V2EyeballTime.convert(" 2026-11-12 ", "0005", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Asia/Shanghai"));
        assertThat(result).isEqualTo(new V2EyeballTime.Result(" 2026-11-12 ", "0005",
            V2EyeballTime.Basis.BROWSER_LOCAL, "Asia/Shanghai", "2026-11-11", "16:05", null));
    }

    @Test
    void serverGeneratedUtcDoesNotReceiveTheBrowsersOffsetAgain() {
        var result = V2EyeballTime.convert("2026-11-12", "0005", V2EyeballTime.Basis.SERVER_UTC,
            ZoneId.of("Asia/Shanghai"));
        assertThat(result.utcDate()).isEqualTo("2026-11-12");
        assertThat(result.utcTime()).isEqualTo("00:05");
        assertThat(result.sourceZone()).isEqualTo("Z");
        assertThat(result.problem()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1400-1700", " 14:00-17:00 "})
    void activityRangeUsesItsStartInTheSourceZoneAndKeepsTheWholeOriginalText(String time) {
        var result = V2EyeballTime.convert(" 2026-11-12 ", time, V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Asia/Shanghai"));
        assertThat(result).isEqualTo(new V2EyeballTime.Result(" 2026-11-12 ", time,
            V2EyeballTime.Basis.BROWSER_LOCAL, "Asia/Shanghai", "2026-11-12", "06:00", null));
    }

    @ParameterizedTest
    @CsvSource({"2026-11-12,2300-0100,Asia/Shanghai,2026-11-12,15:00",
        "2026-01-01,0030-0130,Asia/Shanghai,2025-12-31,16:30",
        "2026-12-31,23:45-00:15,America/New_York,2027-01-01,04:45"})
    void rangeStartsKeepTheOriginalDateBeforeConvertingAcrossUtcDaysAndYears(
        String date, String time, String zone, String utcDate, String utcTime) {
        var result = V2EyeballTime.convert(date, time, V2EyeballTime.Basis.BROWSER_LOCAL, ZoneId.of(zone));
        assertThat(result.utcDate()).isEqualTo(utcDate);
        assertThat(result.utcTime()).isEqualTo(utcTime);
        assertThat(result.problem()).isNull();
    }

    @Test
    void anExplicitUtcBasisAlsoKeepsTheRangeStartWithoutAnotherOffset() {
        var result = V2EyeballTime.convert("2026-11-12", "1400-1700", V2EyeballTime.Basis.SERVER_UTC,
            ZoneId.of("Asia/Shanghai"));
        assertThat(result).isEqualTo(new V2EyeballTime.Result("2026-11-12", "1400-1700",
            V2EyeballTime.Basis.SERVER_UTC, "Z", "2026-11-12", "14:00", null));
    }

    @ParameterizedTest
    @CsvSource({"2026-07-01,12:00,16:00", "2026-12-01,12:00,17:00", "2026-12-01,120045,17:00:45"})
    void usesTheRecordedDatesOffsetAndRetainsSecondsWhenPresent(String date, String time, String expected) {
        var result = V2EyeballTime.convert(date, time, V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("America/New_York"));
        assertThat(result.utcDate()).isEqualTo(date);
        assertThat(result.utcTime()).isEqualTo(expected);
        assertThat(result.problem()).isNull();
    }

    @Test
    void positiveAndNegativeOffsetsMayChangeTheYear() {
        var east = V2EyeballTime.convert("2026-01-01", "00:15", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Pacific/Kiritimati"));
        var west = V2EyeballTime.convert("2026-12-31", "23:45", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Pacific/Honolulu"));
        assertThat(east.utcDate()).isEqualTo("2025-12-31");
        assertThat(east.utcTime()).isEqualTo("10:15");
        assertThat(west.utcDate()).isEqualTo("2027-01-01");
        assertThat(west.utcTime()).isEqualTo("09:45");
    }

    @ParameterizedTest
    @CsvSource({"2026-03-08,02:30,NONEXISTENT_LOCAL_TIME", "2026-11-01,01:30,AMBIGUOUS_LOCAL_TIME",
        "2026-03-08,0230-0400,NONEXISTENT_LOCAL_TIME", "2026-11-01,01:30-04:00,AMBIGUOUS_LOCAL_TIME"})
    void reportsDstGapsAndOverlapsWithoutChoosingAnotherInstant(String date, String time, V2EyeballTime.Problem problem) {
        var result = V2EyeballTime.convert(date, time, V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("America/New_York"));
        assertThat(result.originalDate()).isEqualTo(date);
        assertThat(result.originalTime()).isEqualTo(time);
        assertThat(result.utcDate()).isNull();
        assertThat(result.utcTime()).isNull();
        assertThat(result.problem()).isEqualTo(problem);
    }

    @ParameterizedTest
    @CsvSource({"2026-02-30,1200,INVALID_DATE", "0000-01-01,1200,INVALID_DATE",
        "2026-11-12,2400,INVALID_TIME", "2026-02-30,1400-1700,INVALID_DATE",
        "2026-11-12,1260,INVALID_TIME", "2026-11-12,12:00Z,INVALID_TIME"})
    void reportsMalformedValuesInsteadOfUsingCurrentTime(
        String date, String time, V2EyeballTime.Problem problem) {
        assertThat(V2EyeballTime.convert(date, time, V2EyeballTime.Basis.SERVER_UTC, null).problem()).isEqualTo(problem);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1400-2400", "1460-1700", "1400-1760", "14:00-17:60", "1400-",
        "-1700", "1400-1700-1800", "1400~1700", "1400–1700", "1400-17:00", "14:00-1700",
        "140000-170000", "14:00:00-17:00:00"})
    void rejectsInvalidEndpointsAndUnsupportedRangeFormatsWithoutDiscardingOriginalText(String time) {
        var result = V2EyeballTime.convert("2026-11-12", time, V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Asia/Shanghai"));
        assertThat(result.originalTime()).isEqualTo(time);
        assertThat(result.utcDate()).isNull();
        assertThat(result.utcTime()).isNull();
        assertThat(result.problem()).isEqualTo(V2EyeballTime.Problem.INVALID_TIME);
    }

    @Test
    void missingHistoricalFieldsStayMissingAndDoNotRequireAZone() {
        var result = V2EyeballTime.convert(null, " ", V2EyeballTime.Basis.BROWSER_LOCAL, null);
        assertThat(result.utcDate()).isNull();
        assertThat(result.utcTime()).isNull();
        assertThat(result.originalTime()).isEqualTo(" ");
        assertThat(result.problem()).isNull();
    }

    @Test
    void unknownBrowserZoneDoesNotBecomeServerTimeOrUtc() {
        assertThat(V2EyeballTime.convert("2026-11-12", "1200", V2EyeballTime.Basis.BROWSER_LOCAL, null).problem())
            .isEqualTo(V2EyeballTime.Problem.SOURCE_ZONE_REQUIRED);
    }

    @Test
    void partialLocalValuesRequireEnoughInformationForTheHistoricalOffset() {
        assertThat(V2EyeballTime.convert("2026-11-12", null, V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Asia/Shanghai")).problem()).isEqualTo(V2EyeballTime.Problem.LOCAL_DATE_REQUIRES_TIME);
        assertThat(V2EyeballTime.convert(null, "1200", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("America/New_York")).problem()).isEqualTo(V2EyeballTime.Problem.LOCAL_TIME_REQUIRES_DATE);
        assertThat(V2EyeballTime.convert("2026-11-12", null, V2EyeballTime.Basis.SERVER_UTC, null).utcDate())
            .isEqualTo("2026-11-12");
        assertThat(V2EyeballTime.convert(null, "1200", V2EyeballTime.Basis.SERVER_UTC, null).utcTime())
            .isEqualTo("12:00");
        assertThat(V2EyeballTime.convert(null, "1200", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneOffset.ofHours(8)).utcTime()).isEqualTo("04:00");
    }

    @Test
    void rangeStartWithoutADateKeepsTheExistingHistoricalOffsetRequirements() {
        assertThat(V2EyeballTime.convert(null, "1400-1700", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneId.of("Asia/Shanghai")).problem()).isEqualTo(V2EyeballTime.Problem.LOCAL_TIME_REQUIRES_DATE);
        assertThat(V2EyeballTime.convert(null, "1400-1700", V2EyeballTime.Basis.SERVER_UTC, null).utcTime())
            .isEqualTo("14:00");
        assertThat(V2EyeballTime.convert(null, "1400-1700", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneOffset.ofHours(8)).utcTime()).isEqualTo("06:00");
    }

    @Test
    void utcConversionDoesNotExceedTheSupportedCivilDateRange() {
        assertThat(V2EyeballTime.convert("0001-01-01", "0000", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneOffset.ofHours(8)).problem()).isEqualTo(V2EyeballTime.Problem.UTC_DATE_OUT_OF_RANGE);
        assertThat(V2EyeballTime.convert("9999-12-31", "2359", V2EyeballTime.Basis.BROWSER_LOCAL,
            ZoneOffset.ofHours(-8)).problem()).isEqualTo(V2EyeballTime.Problem.UTC_DATE_OUT_OF_RANGE);
    }
}
