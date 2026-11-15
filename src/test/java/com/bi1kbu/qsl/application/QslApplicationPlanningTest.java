package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.cardbuild.CardBuildPlanning;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class QslApplicationPlanningTest {
    @Test
    void separatesRequestedDesignsBeforeApplyingExistingCallsignAndCapacityRules() {
        var selected = List.of(
            selection("late", "design-a", "BI1ABC/P", "BG1ABC", "2026-11-03"),
            selection("early", "design-a", " bi1abc/p ", "bg1abc", "2026-11-01"),
            selection("other-design", "design-b", "BI1ABC/P", "BG1ABC", "2026-11-01"),
            selection("middle", "design-a", "BI1ABC/P", "BG1ABC", "2026-11-02"),
            selection("other-station", "design-a", "BI1ABC", "BG1ABC", "2026-11-01"),
            selection("other-call", "design-a", "BI1ABC/P", "BG1ABC/P", "2026-11-01"));

        var plan = QslApplicationPlanning.plan(selected, Map.of("design-a", 2L, "design-b", 4L));

        assertThat(plan).extracting(QslApplicationPlanning.PlannedCard::number)
            .containsExactly(1, 2, 3, 4, 5);
        assertThat(plan).extracting(QslApplicationPlanning.PlannedCard::cardDesignId)
            .containsExactly("design-a", "design-a", "design-a", "design-a", "design-b");
        assertThat(plan.stream().map(card -> card.qsos().stream()
            .map(CardBuildTask.QsoHint::qsoId).toList()).toList())
            .containsExactly(List.of("other-station"), List.of("early", "middle"),
                List.of("late"), List.of("other-call"), List.of("other-design"));
        assertThat(plan.get(1).qsos().getFirst().stationCallsign()).isEqualTo(" bi1abc/p ");
        assertThat(plan.get(1).qsos().getFirst().businessRevision()).isEqualTo("early-revision");
    }

    @Test
    void retainsUnavailableQsoReasonsForReviewWithoutMergingThemIntoUsableCards() {
        var occupied = selection("occupied", "design-a", "BI1ABC", "BG1ABC", "2026-11-01");
        var plan = QslApplicationPlanning.plan(List.of(
            new QslApplicationPlanning.Selection(occupied.cardDesignId(),
                new CardBuildPlanning.Candidate(occupied.candidate().qso(), "已有有效卡片")),
            selection("missing-call", "design-a", null, "BG1ABC", null),
            selection("available", "design-a", "BI1ABC", "BG1ABC", "2026-11-02")),
            Map.of("design-a", 3L));

        assertThat(plan).hasSize(3);
        assertThat(plan.getFirst().qsos()).extracting(CardBuildTask.QsoHint::qsoId)
            .containsExactly("available");
        assertThat(plan).extracting(QslApplicationPlanning.PlannedCard::exclusionReason)
            .containsExactly(null, "已有有效卡片", "双方实际完整呼号有缺项");
    }

    @Test
    void rejectsDuplicateQsoEvenWhenDifferentDesignsWereSelected() {
        assertThatThrownBy(() -> QslApplicationPlanning.plan(List.of(
            selection("same", "design-a", "BI1ABC", "BG1ABC", null),
            selection("same", "design-b", "BI1ABC", "BG1ABC", null)),
            Map.of("design-a", 1L, "design-b", 1L)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复选择");
    }

    @Test
    void acceptsTwentyQsosAndRejectsEmptyOrOversizedSelectionWithoutTruncation() {
        var selected = IntStream.range(0, 21).mapToObj(i -> selection("qso-" + i,
            "design-a", "BI1ABC", "BG1ABC", "2026-11-01")).toList();

        assertThat(QslApplicationPlanning.plan(selected.subList(0, 20), Map.of("design-a", 20L)))
            .singleElement().satisfies(card -> assertThat(card.qsos()).hasSize(20));
        assertThatThrownBy(() -> QslApplicationPlanning.plan(selected, Map.of("design-a", 20L)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1～20");
        assertThatThrownBy(() -> QslApplicationPlanning.plan(List.of(), Map.of("design-a", 20L)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1～20");
    }

    @Test
    void doesNotInventCapacityForMissingOrInvalidDesigns() {
        var selected = List.of(selection("qso", "design-a", "BI1ABC", "BG1ABC", null));
        assertThatThrownBy(() -> QslApplicationPlanning.plan(selected, Map.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("缺少");
        assertThatThrownBy(() -> QslApplicationPlanning.plan(selected, Map.of("design-a", 0L)))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("正整数");
    }

    private static QslApplicationPlanning.Selection selection(String id, String design,
                                                              String station, String call, String date) {
        var hint = new CardBuildTask.QsoHint(id, id + "-revision", station, call, date,
            "12:34:56", "CW", "20m", "14.050");
        return new QslApplicationPlanning.Selection(design, new CardBuildPlanning.Candidate(hint, null));
    }
}
