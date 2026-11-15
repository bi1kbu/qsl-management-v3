package com.bi1kbu.qsl.migration;

import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.DUPLICATE_NAME;
import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.DUPLICATE_SEQUENCE;
import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.INVALID_COUNTER;
import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.INVALID_DATE;
import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.INVALID_NAME;
import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.INVALID_SEQUENCE;
import static com.bi1kbu.qsl.migration.V2ReceiptNumbering.Code.SEQUENCE_EXHAUSTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class V2ReceiptNumberingTest {
    @Test
    void keepsSourceSequencesAndGapsWhileDisplayingTheTargetFormat() {
        var plan = V2ReceiptNumbering.plan(List.of("R0282-20240229", "R0002-20230101", "R0280-20221231"), 282L);

        assertThat(plan.entries()).containsExactly(
            new V2ReceiptNumbering.Entry("R0002-20230101", 2, "R-000002"),
            new V2ReceiptNumbering.Entry("R0280-20221231", 280, "R-000280"),
            new V2ReceiptNumbering.Entry("R0282-20240229", 282, "R-000282"));
        assertThat(plan.maximumExistingSequence()).isEqualTo(282);
        assertThat(plan.allocatedThrough()).isEqualTo(282);
        assertThat(plan.nextSequence()).isEqualTo(283);
        assertThat(plan.requiresHighWatermarkPreservation()).isFalse();
        assertThat(V2ReceiptNumbering.plan(List.of("R0280-20221231", "R0282-20240229", "R0002-20230101"), 282L))
            .isEqualTo(plan);
    }

    @Test
    void acceptsTheSourceVariableWidthAndPositiveLongRangeWithoutTruncation() {
        var plan = V2ReceiptNumbering.plan(List.of(
            "R1-00010101", "R10000-20000229", "R1000000-99991231", "R9223372036854775806-20240101"), null);

        assertThat(plan.entries()).extracting(V2ReceiptNumbering.Entry::number)
            .containsExactly("R-000001", "R-010000", "R-1000000", "R-9223372036854775806");
        assertThat(plan.nextSequence()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void missingOrLowerCountersUseExistingMaximumAndAnEmptySourceStartsAtOne() {
        for (Long counter : Arrays.asList(null, 0L, 1L, 40L)) {
            var plan = V2ReceiptNumbering.plan(List.of("R0040-20240101"), counter);
            assertThat(plan.sourceCounter()).isEqualTo(counter);
            assertThat(plan.allocatedThrough()).isEqualTo(40);
            assertThat(plan.nextSequence()).isEqualTo(41);
            assertThat(plan.requiresHighWatermarkPreservation()).isFalse();
        }
        var empty = V2ReceiptNumbering.plan(List.of(), null);
        assertThat(empty.entries()).isEmpty();
        assertThat(empty.maximumExistingSequence()).isZero();
        assertThat(empty.nextSequence()).isEqualTo(1);
        assertThat(empty.requiresHighWatermarkPreservation()).isFalse();
    }

    @Test
    void higherCounterIsExposedAndNeverReplacedByTheRecordMaximumOrFakeItems() {
        var plan = V2ReceiptNumbering.plan(List.of("R0040-20240101"), 50L);

        assertThat(plan.entries()).hasSize(1);
        assertThat(plan.maximumExistingSequence()).isEqualTo(40);
        assertThat(plan.sourceCounter()).isEqualTo(50);
        assertThat(plan.allocatedThrough()).isEqualTo(50);
        assertThat(plan.nextSequence()).isEqualTo(51);
        assertThat(plan.requiresHighWatermarkPreservation()).isTrue();

        var empty = V2ReceiptNumbering.plan(List.of(), 50L);
        assertThat(empty.entries()).isEmpty();
        assertThat(empty.maximumExistingSequence()).isZero();
        assertThat(empty.nextSequence()).isEqualTo(51);
        assertThat(empty.requiresHighWatermarkPreservation()).isTrue();
    }

    @Test
    void rejectsRepeatedNamesAndNumericAliasesWithOneBasedConflictPositions() {
        var error = assertThrows(V2ReceiptNumbering.InvalidNumbering.class, () -> V2ReceiptNumbering.plan(
            List.of("R0007-20240101", "R0007-20240101", "R0007-20240102", "R07-20240101"), null));

        assertThat(error.problems()).containsExactly(
            new V2ReceiptNumbering.Problem(DUPLICATE_NAME, 2, 1),
            new V2ReceiptNumbering.Problem(DUPLICATE_SEQUENCE, 3, 1),
            new V2ReceiptNumbering.Problem(DUPLICATE_SEQUENCE, 4, 1));
    }

    @Test
    void reportsInvalidSourceShapesInInputOrderWithoutExposingTheirText() {
        var names = Arrays.asList(null, "", " ", "R-000001", "r0001-20240101", " R0001-20240101",
            "R0001-20240101 ", "R0001-2024011", "R0001-202401010", "R+1-20240101",
            "R１-20240101", "SYNTHETIC_PRIVATE_FIELD@example.invalid");
        var error = assertThrows(V2ReceiptNumbering.InvalidNumbering.class,
            () -> V2ReceiptNumbering.plan(names, null));

        assertThat(error.problems()).hasSize(names.size());
        for (int index = 0; index < names.size(); index++) {
            assertThat(error.problems().get(index))
                .isEqualTo(new V2ReceiptNumbering.Problem(INVALID_NAME, index + 1, null));
        }
        assertThat(error).hasMessageNotContaining("SYNTHETIC_PRIVATE_FIELD")
            .hasMessageNotContaining("example.invalid").hasNoCause();
    }

    @Test
    void rejectsZeroAndOverflowingSequencesInsteadOfWrappingOrRenumbering() {
        var error = assertThrows(V2ReceiptNumbering.InvalidNumbering.class, () -> V2ReceiptNumbering.plan(
            List.of("R0000-20240101", "R9223372036854775808-20240101", "R999999999999999999999999-20240101"), null));

        assertThat(error.problems()).containsExactly(
            new V2ReceiptNumbering.Problem(INVALID_SEQUENCE, 1, null),
            new V2ReceiptNumbering.Problem(INVALID_SEQUENCE, 2, null),
            new V2ReceiptNumbering.Problem(INVALID_SEQUENCE, 3, null));
        assertThat(error).hasNoCause().hasMessageNotContaining("9223372036854775808");
    }

    @Test
    void rejectsInvalidCalendarDatesRatherThanNormalizingThem() {
        var error = assertThrows(V2ReceiptNumbering.InvalidNumbering.class, () -> V2ReceiptNumbering.plan(
            List.of("R0001-20230229", "R0002-19000229", "R0003-20240431", "R0004-20241301",
                "R0005-20240001", "R0006-20240100", "R0007-00000101"), null));

        assertThat(error.problems()).hasSize(7);
        assertThat(error.problems()).extracting(V2ReceiptNumbering.Problem::code).containsOnly(INVALID_DATE);
    }

    @Test
    void negativeCounterIsInvalidAndMissingInputIsNotTreatedAsAnEmptySource() {
        var error = assertThrows(V2ReceiptNumbering.InvalidNumbering.class,
            () -> V2ReceiptNumbering.plan(List.of("R0001-20240101"), -1L));

        assertThat(error.problems()).containsExactly(new V2ReceiptNumbering.Problem(INVALID_COUNTER, null, null));
        assertThatThrownBy(() -> V2ReceiptNumbering.plan(null, null))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("names are required");
    }

    @Test
    void exhaustedSourceSequenceOrCounterBlocksAnOverflowedNextNumber() {
        var recordError = assertThrows(V2ReceiptNumbering.InvalidNumbering.class,
            () -> V2ReceiptNumbering.plan(List.of("R9223372036854775807-20240101"), null));
        var counterError = assertThrows(V2ReceiptNumbering.InvalidNumbering.class,
            () -> V2ReceiptNumbering.plan(List.of("R0001-20240101"), Long.MAX_VALUE));

        var expected = new V2ReceiptNumbering.Problem(SEQUENCE_EXHAUSTED, null, null);
        assertThat(recordError.problems()).containsExactly(expected);
        assertThat(counterError.problems()).containsExactly(expected);
    }
}
