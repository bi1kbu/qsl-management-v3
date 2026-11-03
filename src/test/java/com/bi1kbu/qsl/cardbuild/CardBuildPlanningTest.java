package com.bi1kbu.qsl.cardbuild;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class CardBuildPlanningTest {
    @Test
    void groupsByBothCompleteCallsignsAndSplitsChronologicallyAtCapacity() {
        var plan = CardBuildPlanning.group(List.of(
            candidate("late", " bi1abc/p ", " ja1xyz ", "2025-02-02", "10:00:00"),
            candidate("early", "BI1ABC/P", "JA1XYZ", "2025-02-01", "09:00:00"),
            candidate("middle", "BI1ABC/P", "JA1XYZ", "2025-02-02", "08:00:00"),
            candidate("other-station", "BI1ABC", "JA1XYZ", "2025-02-01", "07:00:00"),
            candidate("other-call", "BI1ABC/P", "JA1XYZ/P", "2025-02-01", "07:00:00")), 2);

        assertThat(plan).hasSize(4);
        assertThat(plan.stream().map(card -> card.qsos().stream()
            .map(CardBuildTask.QsoHint::qsoId).toList()).toList())
            .containsExactly(List.of("other-station"), List.of("early", "middle"),
                List.of("late"), List.of("other-call"));
        assertThat(plan.get(2).qsos().getFirst().stationCallsign()).isEqualTo(" bi1abc/p ");
        assertThat(plan.stream().map(CardBuildTask.PlanCard::number)).containsExactly(1, 2, 3, 4);
    }

    @Test
    void preservesReasonsForExcludedQsosWithoutCreatingCards() {
        var missing = candidate("missing", null, "JA1XYZ", null, null);
        var occupied = new CardBuildPlanning.Candidate(
            hint("occupied", "BI1ABC", "JA1XYZ", null, null), "通联已关联未释放卡片");

        var plan = CardBuildPlanning.group(List.of(missing, occupied), 1);

        assertThat(plan).extracting(CardBuildTask.PlanCard::exclusionReason)
            .containsExactly("双方实际完整呼号有缺项", "通联已关联未释放卡片");
        assertThat(plan).allSatisfy(card -> assertThat(card.qsos()).hasSize(1));
    }

    @Test
    void rejectsZeroCapacity() {
        assertThatThrownBy(() -> CardBuildPlanning.group(List.of(), 0))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static CardBuildPlanning.Candidate candidate(String id, String station, String call,
                                                          String date, String time) {
        return new CardBuildPlanning.Candidate(hint(id, station, call, date, time), null);
    }

    private static CardBuildTask.QsoHint hint(String id, String station, String call,
                                              String date, String time) {
        return new CardBuildTask.QsoHint(id, id + "-revision", station, call, date, time, "CW", "20m", "14.050");
    }
}
