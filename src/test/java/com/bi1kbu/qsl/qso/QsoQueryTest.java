package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class QsoQueryTest {
    @Test
    void usesOnlyKnownSortableColumnsAndKeepsTiesStable() {
        var order = QsoQuery.page(2, 20).ordered("STATION", "ASC").order();
        assertThat(order.getOrderFor("stationCallsign").isAscending()).isTrue();
        assertThat(order.getOrderFor("metadata.name").isAscending()).isTrue();
        assertThat(QsoQuery.page(1, 20).ordered("TIME", "DESC").order().getOrderFor("occurredAt").isDescending()).isTrue();
        invalid(() -> QsoQuery.page(1, 20).ordered("metadata.name", "ASC"));
        invalid(() -> QsoQuery.page(1, 20).ordered("CALL", "DOWN"));
    }

    @Test
    void filtersNormalizeCaseAndWhitespaceWithoutRemovingCounterpartSuffix() {
        var query = QsoQuery.of("2026-10-01", "2026-10-22", " activity-a ", "20m", "ft8", " bg4abc/p ", 1, 20);
        assertThat(query.activityId()).isEqualTo("activity-a");
        assertThat(query.band()).isEqualTo("20M");
        assertThat(query.mode()).isEqualTo("FT8");
        assertThat(query.call()).isEqualTo("BG4ABC/P");
        assertThat(query.call()).isNotEqualTo(QsoQuery.key("BG4ABC"));
        assertThat(query.from()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(query.to()).isEqualTo(LocalDate.of(2026, 10, 22));
    }

    @Test
    void keywordIgnoresCaseAndSurroundingWhitespaceAndAcceptsUpTo253Characters() {
        assertThat(QsoQuery.of(null, null, null, null, null, null, " ft8 ", 1, 20).keyword()).isEqualTo("FT8");
        assertThat(QsoQuery.of(null, null, null, null, null, null, "  ", 1, 20).keyword()).isNull();
        assertThat(QsoQuery.of(null, null, null, null, null, null, "a".repeat(253), 1, 20).keyword())
            .hasSize(253);
        invalid(() -> QsoQuery.of(null, null, null, null, null, null, "a".repeat(254), 1, 20));
    }

    @Test
    void optionalBoundariesAcceptSameDayLeapDayAndAnySpan() {
        assertThat(QsoQuery.of("2024-02-29", "2024-02-29", null, null, null, null, 1, 20).from())
            .isEqualTo(LocalDate.of(2024, 2, 29));
        assertThat(QsoQuery.of("0001-01-01", "9999-12-31", null, null, null, null, 1, 20).to())
            .isEqualTo(LocalDate.of(9999, 12, 31));
        assertThat(QsoQuery.of(null, "2026-10-22", null, null, null, null, 1, 20).from()).isNull();
        assertThat(QsoQuery.of("2026-10-22", null, null, null, null, null, 1, 20).to()).isNull();
        assertThat(QsoQuery.page(1, 20).from()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0000-01-01", "2026-2-2", "2026-02-29", "2026-13-01", "2026-01-32", " 2026-10-22", "2026-10-22T00:00:00Z"})
    void malformedOrImpossibleDatesAreRejected(String value) {
        invalid(() -> QsoQuery.of(value, null, null, null, null, null, 1, 20));
        invalid(() -> QsoQuery.of(null, value, null, null, null, null, 1, 20));
    }

    @Test
    void reverseRangeInvalidPageAndOversizedFiltersAreRejected() {
        invalid(() -> QsoQuery.of("2026-10-23", "2026-10-22", null, null, null, null, 1, 20));
        invalid(() -> QsoQuery.page(0, 20));
        invalid(() -> QsoQuery.page(1, 0));
        invalid(() -> QsoQuery.page(1, 101));
        invalid(() -> QsoQuery.of(null, null, "a".repeat(101), null, null, null, 1, 20));
        invalid(() -> QsoQuery.of(null, null, null, "b".repeat(21), null, null, 1, 20));
        invalid(() -> QsoQuery.of(null, null, null, null, "m".repeat(41), null, 1, 20));
        invalid(() -> QsoQuery.of(null, null, null, null, null, "c".repeat(65), 1, 20));
    }

    @Test
    void occurrenceKeysUseQsoTimeAndCompareMinutePrecisionWithoutWritingSeconds() {
        var minute = qso("12:34");
        var second = qso("12:34:00");
        var later = qso("12:34:01");
        assertThat(QsoQuery.occurredAt(minute)).isEqualTo("2026-10-17T12:34:00")
            .isEqualTo(QsoQuery.occurredAt(second)).isLessThan(QsoQuery.occurredAt(later));
        assertThat(minute.getSpec().fields().timeOn()).isEqualTo("12:34");
        assertThat(second.getSpec().fields().timeOn()).isEqualTo("12:34:00");
        assertThat(QsoQuery.occurredAt(qso(null))).isEqualTo("2026-10-17");
    }

    @Test
    void occurrenceKeyAllowsMissingHistoricalDateOrTime() {
        assertThat(QsoQuery.occurredAt(qso(null, null))).isNull();
        assertThat(QsoQuery.occurredAt(qso(LocalDate.of(2026, 10, 17), null)))
            .isEqualTo("2026-10-17");
    }

    private static Qso qso(String time) {
        return qso(LocalDate.of(2026, 10, 17), time);
    }

    private static Qso qso(LocalDate date, String time) {
        var value = new Qso();
        value.setSpec(new Qso.Spec("instance-a", "activity-a", new QsoFields(date,
            time, "BI1KBU", "BG4ABC", "FT8", "20m", null, "北京", null, "上海", null, null,
            null, null, null, null, null, null, null, null, null),
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        return value;
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
