package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

class QsoFieldMergeTest {
    @Test
    void fillsEmptyValuesAndKeepsDomesticAndInternationalFieldsIndependent() {
        var current = fields("BG4ABC", null, null, new BigDecimal("14.0"), details(null));
        var incoming = fields(null, null, "南京", new BigDecimal("14.000"), details("Nanjing"));

        var preview = QsoFieldMerge.preview(current, incoming);

        assertThat(preview.fields().call()).isEqualTo("BG4ABC");
        assertThat(preview.fields().qth()).isEqualTo("南京");
        assertThat(preview.fields().freq()).isEqualByComparingTo("14");
        assertThat(preview.fields().details().qthIntl()).isEqualTo("Nanjing");
        assertThat(preview.differences()).extracting(QsoFieldMerge.Diff::field)
            .containsExactly("qth", "qthIntl");
        assertThat(preview.differences()).extracting(QsoFieldMerge.Diff::kind)
            .containsOnly(QsoFieldMerge.DiffKind.FILL);
    }

    @Test
    void leavesBothAbsentDetailsAbsentAndDoesNotClearMissingIncomingValues() {
        var current = fields("BG4ABC", "12:34", "南京", null, null);
        var incoming = fields(null, null, null, null, null);

        var result = QsoFieldMerge.fillEmpty(current, incoming);

        assertThat(result.details()).isNull();
        assertThat(result.call()).isEqualTo("BG4ABC");
        assertThat(result.timeOn()).isEqualTo("12:34");
        assertThat(result.qth()).isEqualTo("南京");
    }

    @Test
    void mergesDifferentDetailsFieldsWithoutReplacingTheDetailsGroup() {
        var current = fields(null, null, null, null, details("old intl"));
        var incoming = fields(null, null, null, null, detailsWith("new intl", "comment"));

        var result = QsoFieldMerge.fillEmpty(current, incoming);

        assertThat(result.details().qthIntl()).isEqualTo("old intl");
        assertThat(result.details().comment()).isEqualTo("comment");
    }

    @Test
    void requiresExactlyTheConflictChoices() {
        var current = fields("OLD", null, null, null, null);
        var incoming = fields("NEW", null, null, null, null);

        assertThatIllegalArgumentException().isThrownBy(() -> QsoFieldMerge.resolve(current, incoming, Map.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> QsoFieldMerge.resolve(current, incoming,
            Map.of("call", QsoFieldMerge.Choice.INCOMING, "qth", QsoFieldMerge.Choice.EXISTING)));
        assertThat(QsoFieldMerge.resolve(current, incoming, Map.of("call", QsoFieldMerge.Choice.INCOMING)).call())
            .isEqualTo("NEW");
        assertThat(QsoFieldMerge.resolve(current, incoming, Map.of("call", QsoFieldMerge.Choice.EXISTING)).call())
            .isEqualTo("OLD");
    }

    @Test
    void treatsMinuteAndSecondTextAsDifferentValues() {
        var minute = fields(null, "12:34", null, null, null);
        var second = fields(null, "12:34:00", null, null, null);

        assertThat(QsoFieldMerge.preview(minute, second).differences())
            .contains(new QsoFieldMerge.Diff("timeOn", "12:34", "12:34:00", QsoFieldMerge.DiffKind.CONFLICT));
    }

    private static QsoFields fields(String call, String timeOn, String qth, BigDecimal freq, QsoDetails details) {
        return new QsoFields(null, timeOn, null, call, null, null, freq, null, null, qth, null,
            null, null, null, null, null, null, null, null, null, null, details);
    }

    private static QsoDetails details(String qthIntl) {
        return detailsWith(qthIntl, null);
    }

    private static QsoDetails detailsWith(String qthIntl, String comment) {
        return new QsoDetails(
            null, null, null, null, null, null, null, null,
            null, null, null, comment, null, null, null, null,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, qthIntl,
            null, null, null, null, null, null, null, null,
            null, null, null, null, null
        );
    }
}
