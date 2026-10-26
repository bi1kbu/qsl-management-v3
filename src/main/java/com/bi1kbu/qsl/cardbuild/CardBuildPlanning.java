package com.bi1kbu.qsl.cardbuild;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Freezes one physical card per capacity slice, without changing the source QSO text. */
public final class CardBuildPlanning {
    private CardBuildPlanning() { }

    public record Candidate(CardBuildTask.QsoHint qso, String exclusionReason) { }

    public static List<CardBuildTask.PlanCard> group(List<Candidate> candidates, long capacity) {
        if (capacity < 1) { throw new IllegalArgumentException("卡款通联容量须为正整数"); }
        var groups = new TreeMap<String, List<CardBuildTask.QsoHint>>();
        var excluded = new ArrayList<Candidate>();
        for (var candidate : candidates) {
            var hint = candidate.qso();
            String station = key(hint.stationCallsign());
            String call = key(hint.call());
            if (candidate.exclusionReason() != null || station == null || call == null) {
                excluded.add(new Candidate(hint, candidate.exclusionReason() == null
                    ? "双方实际完整呼号有缺项" : candidate.exclusionReason()));
            } else {
                groups.computeIfAbsent(station + "\u0000" + call, ignored -> new ArrayList<>()).add(hint);
            }
        }
        var plan = new ArrayList<CardBuildTask.PlanCard>();
        int number = 1;
        Comparator<CardBuildTask.QsoHint> order = Comparator
            .comparing(CardBuildPlanning::occurredAt, Comparator.nullsLast(String::compareTo))
            .thenComparing(CardBuildTask.QsoHint::qsoId);
        for (Map.Entry<String, List<CardBuildTask.QsoHint>> entry : groups.entrySet()) {
            var sorted = entry.getValue().stream().sorted(order).toList();
            int slice = (int) Math.min(capacity, sorted.size());
            for (int from = 0; from < sorted.size(); from += slice) {
                plan.add(new CardBuildTask.PlanCard(number++, sorted.subList(from,
                    Math.min(from + slice, sorted.size())), null));
            }
        }
        for (var candidate : excluded) {
            plan.add(new CardBuildTask.PlanCard(number++, List.of(candidate.qso()), candidate.exclusionReason()));
        }
        return List.copyOf(plan);
    }

    private static String key(String value) {
        return value == null || value.isBlank() ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    private static String occurredAt(CardBuildTask.QsoHint hint) {
        return hint.qsoDate() == null ? null
            : hint.qsoDate() + "T" + (hint.timeOn() == null ? "" : hint.timeOn());
    }
}
