package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static run.halo.app.extension.index.query.Queries.between;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.or;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.ListOptions;

class ReceivedQueryTest {
    @Test
    void combinesExactKindNumberCallsignSubjectAndInclusiveCrossYearDatesBeforePaging() {
        var query = ReceivedQuery.of(ReceivedItem.Kind.QSL, " R-000007 ", " ja1abc/p ",
            "2025-12-31", "2026-01-02", null, 2, 100);
        assertThat(query.sequence()).isEqualTo(7L);
        assertThat(query.call()).isEqualTo("JA1ABC");
        assertThat(query.from()).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(query.to()).isEqualTo(LocalDate.of(2026, 1, 2));
        assertThat(query.options("a", false)).isEqualTo(ListOptions.builder()
            .andQuery(equal("spec.callsignId", "a")).andQuery(equal("softDeleted", "false"))
            .andQuery(equal("spec.fields.kind", "QSL")).andQuery(equal("spec.sequence", "7"))
            .andQuery(equal("callSubject", "JA1ABC"))
            .andQuery(between("spec.fields.receivedDate", "2025-12-31", true, "2026-01-02", true)).build());
        assertThat(ReceivedQuery.sort().getOrderFor("spec.sequence").isDescending()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"r-000,R-000,R-000", "1Abc,1ABC,1ABC", "ja1abc/mm,JA1ABC/MM,JA1ABC"})
    void partialNumberOrSubjectIsIntersectedWithExactFiltersAndCurrentScope(String keyword, String number, String subject) {
        var query = ReceivedQuery.of(ReceivedItem.Kind.QSL, "R-000007", "JA1ABC/P",
            "2025-12-31", null, " " + keyword + " ", 2, 10);
        assertThat(query.options("station-b", true)).isEqualTo(ListOptions.builder()
            .andQuery(equal("spec.callsignId", "station-b")).andQuery(equal("softDeleted", "true"))
            .andQuery(equal("spec.fields.kind", "QSL")).andQuery(equal("spec.sequence", "7"))
            .andQuery(equal("callSubject", "JA1ABC"))
            .andQuery(between("spec.fields.receivedDate", "2025-12-31", true, "9999-12-31", true))
            .andQuery(or(contains("displayNumber", number), contains("callSubject", subject)))
            .build());
    }

    @Test
    void eitherDateBoundaryMayBeOmittedAndSingleDayIncludesBothEnds() {
        for (String absent : Arrays.asList(null, "", "  ")) {
            assertThat(ReceivedQuery.of(null, null, null, "2026-10-27", absent, null, 1, 20).options("a", false))
                .isEqualTo(options("2026-10-27", "9999-12-31"));
            assertThat(ReceivedQuery.of(null, null, null, absent, "2026-10-27", null, 1, 20).options("a", false))
                .isEqualTo(options("0001-01-01", "2026-10-27"));
        }
        assertThat(ReceivedQuery.of(null, null, null, "2026-10-27", "2026-10-27", null, 1, 20).options("a", false))
            .isEqualTo(options("2026-10-27", "2026-10-27"));
    }

    @Test
    void optionalBlankFiltersAreAbsentAndFullSupportedDateRangeHasNoSpanLimit() {
        for (String absent : Arrays.asList(null, "", " \t ")) {
            var query = ReceivedQuery.of(null, absent, absent, absent, absent, absent, 1, 20);
            assertThat(query.sequence()).isNull();
            assertThat(query.call()).isNull();
            assertThat(query.from()).isNull();
            assertThat(query.to()).isNull();
            assertThat(query.options("a", true)).isEqualTo(ListOptions.builder()
                .andQuery(equal("spec.callsignId", "a")).andQuery(equal("softDeleted", "true")).build());
        }
        assertThat(ReceivedQuery.of(null, null, null, " 0001-01-01 ", " 9999-12-31 ", null, 1, 20).options("a", false))
            .isEqualTo(options("0001-01-01", "9999-12-31"));
        assertThat(ReceivedQuery.of(null, null, null, "2024-02-29", "2024-03-01", null, 1, 20).from())
            .isEqualTo(LocalDate.of(2024, 2, 29));
    }

    @Test
    void invalidDatesAndReversedRangeAreRejectedRatherThanBroadened() {
        for (String invalid : List.of("0000-01-01", "10000-01-01", "2026-02-29", "2026-13-01", "2026-1-01",
            "2026-10-27T00:00:00Z", "not-a-date")) {
            invalid(() -> ReceivedQuery.of(null, null, null, invalid, null, null, 1, 20));
            invalid(() -> ReceivedQuery.of(null, null, null, null, invalid, null, 1, 20));
        }
        invalid(() -> ReceivedQuery.of(null, null, null, "2026-01-01", "2025-12-31", null, 1, 20));
    }

    @Test
    void exactNumberSupportsExtendedDigitsButRejectsNoncanonicalAndOverflowValues() {
        assertThat(ReceivedQuery.of(null, "R-1000000", null, null, null, null, 1, 20).sequence()).isEqualTo(1000000L);
        assertThat(ReceivedQuery.of(null, "R-9223372036854775807", null, null, null, null, 1, 20).sequence()).isEqualTo(Long.MAX_VALUE);
        for (String number : List.of("R-1", "r-000001", "R-000000", "R-0000001", "R-9223372036854775808")) {
            invalid(() -> ReceivedQuery.of(null, number, null, null, null, null, 1, 20));
        }
    }

    @Test
    void rejectsInvalidPaginationAndLongCallsignWithoutAddingWildcards() {
        invalid(() -> ReceivedQuery.of(null, null, null, null, null, null, 0, 20));
        invalid(() -> ReceivedQuery.of(null, null, null, null, null, null, 1, 0));
        invalid(() -> ReceivedQuery.of(null, null, null, null, null, null, 1, 101));
        invalid(() -> ReceivedQuery.of(null, null, "A".repeat(65), null, null, null, 1, 20));
        invalid(() -> ReceivedQuery.of(null, null, "F/JA1ABC/P", null, null, null, 1, 20));
        invalid(() -> ReceivedQuery.of(null, null, null, null, null, "A".repeat(254), 1, 20));
        assertThat(ReceivedQuery.of(null, null, null, null, null, "A".repeat(253), 1, 20)
            .keyword()).hasSize(253);
        assertThat(ReceivedQuery.of(null, null, "ja1abc/p", null, null, null, 1, 20).options("a", false))
            .isEqualTo(ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
                .andQuery(equal("softDeleted", "false")).andQuery(equal("callSubject", "JA1ABC")).build());
    }

    private static ListOptions options(String from, String to) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", "a"))
            .andQuery(equal("softDeleted", "false"))
            .andQuery(between("spec.fields.receivedDate", from, true, to, true)).build();
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
