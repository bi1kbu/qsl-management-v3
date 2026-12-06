package com.bi1kbu.qsl.migration;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Plans reviewed Card links without creating or splitting physical received items. */
public final class V2ReceivedLinkPlanning {
    private V2ReceivedLinkPlanning() { }

    /** Candidates are real target cards expanded only from the receipt's explicit old card relations. */
    public record Candidate(String callsignId, String cardId, String cardDesignId) { }

    /** A null Choice means undecided; Choice(null) preserves an explicit decision to leave the item unlinked. */
    public record Choice(String cardId, List<String> cardIds) {
        public Choice {
            if (cardId != null && cardIds != null) {
                throw new IllegalArgumentException("单张与多张关联选择不能同时提交");
            }
            cardIds = cardIds == null ? null : List.copyOf(cardIds);
        }
        /** Published saved reviews used cardId; retain that shape at the migration boundary. */
        public Choice(String cardId) { this(cardId, null); }
        public static Choice multiple(List<String> values) { return new Choice(null, values); }
        public List<String> selectedCardIds() {
            return cardIds != null ? cardIds : cardId == null ? List.of() : List.of(cardId);
        }
    }

    public record Row(String receivedId, String callsignId, List<Candidate> candidates, Choice selection) {
        public Row { candidates = List.copyOf(candidates); }
    }

    public enum ProblemCode {
        INVALID_RECEIVED_ID, DUPLICATE_RECEIVED_ID, CROSS_INSTANCE,
        INVALID_CANDIDATE, DUPLICATE_CANDIDATE, DUPLICATE_SELECTION, SELECTION_NOT_CANDIDATE
    }

    /** A structural source/selection problem; cardId is null when the whole row is affected. */
    public record Problem(ProblemCode code, String cardId) { }

    /** These reasons leave a row undecided; the operator may still explicitly choose no current link. */
    public enum PendingReason {
        CHOICE_REQUIRED, DESIGN_ORDER_MISSING, FIRST_DESIGNS_TIED, FIRST_CARD_AMBIGUOUS
    }

    public record Result(String receivedId, Choice selection, PendingReason pendingReason, List<Problem> problems) {
        public Result { problems = List.copyOf(problems); }
    }

    /** Preserve an unambiguous real old relation before the operator starts reviewing split-card choices. */
    public static List<Result> initialize(String callsignId, List<Row> rows) {
        var results = inspect(callsignId, rows);
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            var result = results.get(index);
            if (result.problems().isEmpty() && row.selection() == null && row.candidates().size() == 1) {
                results.set(index, selected(row, row.candidates().getFirst()));
            }
        }
        return List.copyOf(results);
    }

    /** The supplied order is old StationCard.sortOrder, including any explicit adjustment in the wizard. */
    public static List<Result> chooseFirst(String callsignId, List<Row> rows,
                                           Map<String, Integer> designOrder, Set<String> checkedIds) {
        if (designOrder == null || checkedIds == null) {
            throw new IllegalArgumentException("须提供已确认的卡款顺序和当前勾选来物");
        }
        var results = inspect(callsignId, rows);
        var receivedIds = new HashSet<String>();
        rows.forEach(row -> receivedIds.add(row.receivedId()));
        if (!receivedIds.containsAll(checkedIds)) {
            throw new IllegalArgumentException("勾选来物不在当前关联核对列表中，请重新读取");
        }
        for (int index = 0; index < rows.size(); index++) {
            var row = rows.get(index);
            var result = results.get(index);
            if (!checkedIds.contains(row.receivedId()) || row.selection() != null
                || !result.problems().isEmpty() || row.candidates().isEmpty()) {
                continue;
            }
            // A missing rank could precede every known rank; never silently discard that candidate.
            if (row.candidates().stream().anyMatch(card -> designOrder.get(card.cardDesignId()) == null)) {
                results.set(index, pending(row, PendingReason.DESIGN_ORDER_MISSING));
                continue;
            }
            int first = row.candidates().stream().mapToInt(card -> designOrder.get(card.cardDesignId())).min().orElseThrow();
            var candidates = row.candidates().stream()
                .filter(card -> designOrder.get(card.cardDesignId()) == first).toList();
            if (candidates.size() == 1) {
                results.set(index, selected(row, candidates.getFirst()));
            } else {
                long designs = candidates.stream().map(Candidate::cardDesignId).distinct().count();
                results.set(index, pending(row, designs > 1
                    ? PendingReason.FIRST_DESIGNS_TIED : PendingReason.FIRST_CARD_AMBIGUOUS));
            }
        }
        return List.copyOf(results);
    }

    private static ArrayList<Result> inspect(String callsignId, List<Row> rows) {
        if (blank(callsignId) || rows == null) {
            throw new IllegalArgumentException("须提供迁移目标实例和来物关联核对列表");
        }
        var occurrences = new HashMap<String, Integer>();
        for (var row : rows) { occurrences.merge(row.receivedId(), 1, Integer::sum); }
        var results = new ArrayList<Result>();
        for (var row : rows) {
            var problems = new ArrayList<Problem>();
            if (blank(row.receivedId())) { problems.add(new Problem(ProblemCode.INVALID_RECEIVED_ID, null)); }
            if (occurrences.get(row.receivedId()) > 1) {
                problems.add(new Problem(ProblemCode.DUPLICATE_RECEIVED_ID, null));
            }
            if (!callsignId.equals(row.callsignId())) { problems.add(new Problem(ProblemCode.CROSS_INSTANCE, null)); }
            var cardIds = new HashSet<String>();
            for (var candidate : row.candidates()) {
                if (blank(candidate.cardId()) || blank(candidate.cardDesignId())) {
                    problems.add(new Problem(ProblemCode.INVALID_CANDIDATE, candidate.cardId()));
                }
                if (!callsignId.equals(candidate.callsignId())) {
                    problems.add(new Problem(ProblemCode.CROSS_INSTANCE, candidate.cardId()));
                }
                if (!cardIds.add(candidate.cardId())) {
                    problems.add(new Problem(ProblemCode.DUPLICATE_CANDIDATE, candidate.cardId()));
                }
            }
            if (row.selection() != null) {
                var selected = new HashSet<String>();
                for (var cardId : row.selection().selectedCardIds()) {
                    if (blank(cardId) || !cardIds.contains(cardId)) {
                        problems.add(new Problem(ProblemCode.SELECTION_NOT_CANDIDATE, cardId));
                    }
                    if (!selected.add(cardId)) {
                        problems.add(new Problem(ProblemCode.DUPLICATE_SELECTION, cardId));
                    }
                }
            }
            results.add(new Result(row.receivedId(), row.selection(), problems.isEmpty() && row.selection() == null
                && !row.candidates().isEmpty() ? PendingReason.CHOICE_REQUIRED : null, problems));
        }
        return results;
    }

    private static Result selected(Row row, Candidate candidate) {
        return new Result(row.receivedId(), new Choice(candidate.cardId()), null, List.of());
    }

    private static Result pending(Row row, PendingReason reason) {
        return new Result(row.receivedId(), null, reason, List.of());
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
