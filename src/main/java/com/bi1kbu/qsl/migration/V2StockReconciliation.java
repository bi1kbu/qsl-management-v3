package com.bi1kbu.qsl.migration;

/** Reconciles a design's opening total; reservations are part of blank cards, never extra stock. */
public final class V2StockReconciliation {
    private V2StockReconciliation() { }

    public static Result reconcile(Long sourceBase, long occupiedCards, long reservedCards, Long countedBlankCards) {
        if (occupiedCards < 0 || reservedCards < 0) {
            throw new IllegalArgumentException("Target card counts must be nonnegative");
        }
        Long blanks = countedBlankCards;
        Basis basis;
        if (blanks == null) {
            if (sourceBase == null || sourceBase < 0) {
                return new Result(sourceBase, occupiedCards, reservedCards, null, null, null,
                    Problem.PHYSICAL_COUNT_REQUIRED, null);
            }
            // The confirmed migration rule floors a known total at actual card consumption, not reservations.
            basis = sourceBase < occupiedCards ? Basis.RAISED_TO_OCCUPIED : Basis.SOURCE_TOTAL;
            blanks = Math.max(sourceBase, occupiedCards) - occupiedCards;
        } else {
            basis = Basis.COUNTED_BLANK_CARDS;
        }
        if (blanks < 0) {
            return new Result(sourceBase, occupiedCards, reservedCards, blanks, null, null,
                Problem.NEGATIVE_PHYSICAL_COUNT, null);
        }
        long total;
        try { total = Math.addExact(occupiedCards, blanks); }
        catch (ArithmeticException error) {
            return new Result(sourceBase, occupiedCards, reservedCards, blanks, null, null,
                Problem.TOTAL_OVERFLOW, null);
        }
        long available = blanks - reservedCards;
        return new Result(sourceBase, occupiedCards, reservedCards, blanks, total, available,
            available < 0 ? Problem.RESERVATIONS_EXCEED_BLANK_CARDS : null, basis);
    }

    public enum Basis {
        SOURCE_TOTAL, COUNTED_BLANK_CARDS, RAISED_TO_OCCUPIED
    }

    public enum Problem {
        PHYSICAL_COUNT_REQUIRED, NEGATIVE_PHYSICAL_COUNT, RESERVATIONS_EXCEED_BLANK_CARDS, TOTAL_OVERFLOW
    }

    public record Result(Long sourceBase, long occupiedCards, long reservedCards, Long blankCards,
                         Long targetTotal, Long availableCards, Problem problem, Basis basis) { }
}
