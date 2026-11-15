package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class V2StockReconciliationTest {
    @Test
    void preservesAConsistentOldBaseAndReservesOnlyFromItsRemainingBlanks() {
        assertThat(V2StockReconciliation.reconcile(100L, 30, 10, null))
            .isEqualTo(new V2StockReconciliation.Result(100L, 30, 10, 70L, 100L, 60L, null,
                V2StockReconciliation.Basis.SOURCE_TOTAL));
    }

    @Test
    void usesActualBlankCountWithoutAddingReservationsToTheTotalAgain() {
        assertThat(V2StockReconciliation.reconcile(153L, 175, 10, 40L))
            .isEqualTo(new V2StockReconciliation.Result(153L, 175, 10, 40L, 215L, 30L, null,
                V2StockReconciliation.Basis.COUNTED_BLANK_CARDS));
    }

    @Test
    void knownNonnegativeBaseIsRaisedOnlyToActualConsumption() {
        for (var values : new long[][]{{153, 175}, {0, 1}, {0, Long.MAX_VALUE}}) {
            var result = V2StockReconciliation.reconcile(values[0], values[1], 0, null);
            assertThat(result).isEqualTo(new V2StockReconciliation.Result(values[0], values[1], 0,
                0L, values[1], 0L, null, V2StockReconciliation.Basis.RAISED_TO_OCCUPIED));
        }
        assertThat(V2StockReconciliation.reconcile(0L, 0, 0, null).basis())
            .isEqualTo(V2StockReconciliation.Basis.SOURCE_TOTAL);
    }

    @Test
    void missingOrNegativeBaseNeedsAnExplicitCountInsteadOfAnAssumedZero() {
        for (var sourceBase : new Long[]{null, -1L}) {
            assertThat(V2StockReconciliation.reconcile(sourceBase, 4, 0, null))
                .isEqualTo(new V2StockReconciliation.Result(sourceBase, 4, 0, null, null, null,
                    V2StockReconciliation.Problem.PHYSICAL_COUNT_REQUIRED, null));
            assertThat(V2StockReconciliation.reconcile(sourceBase, 4, 0, 0L))
                .isEqualTo(new V2StockReconciliation.Result(sourceBase, 4, 0, 0L, 4L, 0L,
                    null, V2StockReconciliation.Basis.COUNTED_BLANK_CARDS));
        }
    }

    @Test
    void anOperatorCanCorrectEvenAnOtherwiseConsistentBase() {
        var result = V2StockReconciliation.reconcile(100L, 30, 10, 50L);
        assertThat(result.targetTotal()).isEqualTo(80L);
        assertThat(result.availableCards()).isEqualTo(40L);
        assertThat(result.basis()).isEqualTo(V2StockReconciliation.Basis.COUNTED_BLANK_CARDS);
        assertThat(result.problem()).isNull();
    }

    @Test
    void outstandingRequestsCannotInventStockToCoverAShortfall() {
        var result = V2StockReconciliation.reconcile(100L, 90, 12, null);
        assertThat(result.targetTotal()).isEqualTo(100L);
        assertThat(result.availableCards()).isEqualTo(-2L);
        assertThat(result.problem()).isEqualTo(V2StockReconciliation.Problem.RESERVATIONS_EXCEED_BLANK_CARDS);
    }

    @Test
    void raisingTheTotalToConsumptionStillCannotCoverApplicationReservations() {
        var result = V2StockReconciliation.reconcile(0L, 1, 1, null);
        assertThat(result).isEqualTo(new V2StockReconciliation.Result(0L, 1, 1, 0L, 1L, -1L,
            V2StockReconciliation.Problem.RESERVATIONS_EXCEED_BLANK_CARDS,
            V2StockReconciliation.Basis.RAISED_TO_OCCUPIED));
    }

    @Test
    void allRemainingBlanksCanBeReserved() {
        var result = V2StockReconciliation.reconcile(100L, 90, 10, null);
        assertThat(result.availableCards()).isZero();
        assertThat(result.problem()).isNull();
    }

    @Test
    void negativeCountsAndOverflowDoNotBecomeValidTotals() {
        assertThat(V2StockReconciliation.reconcile(100L, 30, 0, -1L).problem())
            .isEqualTo(V2StockReconciliation.Problem.NEGATIVE_PHYSICAL_COUNT);
        assertThat(V2StockReconciliation.reconcile(100L, 1, 0, Long.MAX_VALUE).problem())
            .isEqualTo(V2StockReconciliation.Problem.TOTAL_OVERFLOW);
        assertThatThrownBy(() -> V2StockReconciliation.reconcile(100L, -1, 0, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> V2StockReconciliation.reconcile(100L, 0, -1, null))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
