package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationFulfilment.ItemState;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.cardbuild.CardBuildTask.QsoHint;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class ApplicationFulfilmentPlanningTest {
    private static final String ID = "application-a";
    private static final String SCOPE = "instance-a";
    private static final String A = "design-a";
    private static final String B = "design-b";

    @Test
    void regroupPreservesCreatedAndEndedIdentitiesAndAllocatesMergedCardsAfterEveryOriginalNumber() {
        var created = allocation(4, A, hint("created", "2026-11-01"));
        var later = allocation(9, A, hint("later", "2026-11-03"));
        var earlier = allocation(6, A, hint("earlier", "2026-11-02"));
        var ended = allocation(12, B, hint("ended", "2026-11-04"));
        var application = application(later, created, ended, earlier);
        var originalAllocations = application.getAllocations();
        application.setItemResults(List.of(createdResult(4, "card-created"), endedResult(12)));
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of(card(created, "card-created")));

        var result = ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 2L));

        assertThat(saved.uncreated()).containsExactly(later, earlier);
        assertThat(saved.uncreatedDesignIds()).containsExactly(A);
        assertThat(result).hasSize(3);
        assertThat(result.get(0)).isSameAs(created);
        assertThat(result.get(1)).isSameAs(ended);
        assertThat(result.get(2).number()).isEqualTo(13);
        assertThat(result.get(2).qsos()).containsExactly(earlier.qsos().getFirst(), later.qsos().getFirst());
        assertThat(result.get(2).commandId(ID)).isNotEqualTo(earlier.commandId(ID)).isNotEqualTo(later.commandId(ID));
        assertThat(ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 2L))).isEqualTo(result);
        assertThat(application.getAllocations()).isSameAs(originalAllocations);
        assertThat(application.getItemResults()).containsExactly(createdResult(4, "card-created"), endedResult(12));
    }

    @Test
    void unchangedGroupingKeepsEverySavedNumberIncludingGapsAndFixedItems() {
        var first = allocation(2, A, hint("one", "2026-11-01"), hint("two", "2026-11-02"));
        var created = allocation(8, B, hint("created", "2026-11-01"));
        var last = allocation(10, B, hint("last", "2026-11-03"));
        var application = application(first, created, last);
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of(card(created, "card-created")));

        var result = ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 2L, B, 1L));

        assertThat(result).isSameAs(saved.allocations());
        assertThat(result).containsExactly(first, created, last);
    }

    @Test
    void noUncreatedItemsNeedsNeitherCurrentDesignCapacityNorNewNumbers() {
        var created = allocation(Integer.MAX_VALUE, A, hint("created", "2026-11-01"));
        var ended = allocation(7, B, hint("ended", "2026-11-01"));
        var application = application(created, ended);
        application.setItemResults(List.of(endedResult(7)));
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of(card(created, "card-created")));

        assertThat(saved.uncreated()).isEmpty();
        assertThat(saved.uncreatedDesignIds()).isEmpty();
        assertThat(ApplicationFulfilmentPlanning.regroup(saved, Map.of())).isSameAs(saved.allocations());
    }

    @Test
    void regroupUsesExistingDesignAndFullCallsignGroupingAndKeepsFrozenHintValues() {
        var late = hint("late", "2026-11-03");
        var early = hint("early", "2026-11-01");
        var suffix = new QsoHint("suffix", "suffix-revision", "BI1ABC/P", "BG1ABC/P",
            "2026-11-02", "12:34:56", "CW", "20m", "14.050");
        var otherDesign = hint("other-design", "2026-11-01");
        var application = application(allocation(1, A, late), allocation(2, A, early),
            allocation(3, A, suffix), allocation(4, B, otherDesign));

        var result = ApplicationFulfilmentPlanning.regroup(
            ApplicationFulfilmentPlanning.inspect(application, List.of()), Map.of(A, 2L, B, 4L));

        assertThat(result).extracting(ApplicationAllocation::number).containsExactly(5, 6, 7);
        assertThat(result).extracting(ApplicationAllocation::cardDesignId).containsExactly(A, A, B);
        assertThat(result.get(0).qsos()).containsExactly(early, late);
        assertThat(result.get(1).qsos()).containsExactly(suffix);
        assertThat(result.get(2).qsos()).containsExactly(otherDesign);
    }

    @Test
    void oneDesignCannotIncreaseReservationsEvenIfAnotherDesignWouldReleaseMore() {
        var application = application(allocation(1, A, hint("a-one", "2026-11-01"), hint("a-two", "2026-11-02")),
            allocation(2, B, hint("b-one", "2026-11-01")), allocation(3, B, hint("b-two", "2026-11-02")),
            allocation(4, B, hint("b-three", "2026-11-03")));
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of());

        conflict("增加申请预占", () -> ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 1L, B, 3L)));
        assertThat(saved.allocations()).isEqualTo(application.getAllocations());
    }

    @Test
    void reducedCapacityCanRedistributeUncreatedQsosWithoutIncreasingReservationCount() {
        var first = hint("one", "2026-11-01");
        var second = hint("two", "2026-11-02");
        var third = hint("three", "2026-11-03");
        var fourth = hint("four", "2026-11-04");
        var application = application(allocation(4, A, first, second, third), allocation(8, A, fourth));
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of());

        var result = ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 2L));

        assertThat(result).extracting(ApplicationAllocation::number).containsExactly(9, 10);
        assertThat(result.get(0).qsos()).containsExactly(first, second);
        assertThat(result.get(1).qsos()).containsExactly(third, fourth);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyUncreatedAllocationCannotBeSilentlyDroppedFromItsReservation(boolean mixed) {
        var empty = allocation(1, A);
        var application = mixed ? application(empty, allocation(2, A, hint("one", "2026-11-01")))
            : application(empty);
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of());

        conflict("缺少冻结通联", () -> ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 2L)));
        assertThat(saved.allocations()).isEqualTo(application.getAllocations());
    }

    @Test
    void changedGroupingRefusesNumberOverflowInsteadOfReusingAnOldCommandIdentity() {
        var application = application(allocation(Integer.MAX_VALUE - 1, A, hint("one", "2026-11-01")),
            allocation(Integer.MAX_VALUE, A, hint("two", "2026-11-02")));
        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of());

        conflict("编号已达到上限", () -> ApplicationFulfilmentPlanning.regroup(saved, Map.of(A, 2L)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-capacity", "zero-capacity", "missing-callsign", "duplicate-qso"})
    void invalidGroupingInputsRemainExplicitConflicts(String invalid) {
        var first = hint("one", "2026-11-01");
        if (invalid.equals("missing-callsign")) {
            first = new QsoHint(first.qsoId(), first.businessRevision(), null, first.call(),
                first.qsoDate(), first.timeOn(), first.mode(), first.band(), first.freq());
        }
        var second = invalid.equals("duplicate-qso") ? first : hint("two", "2026-11-02");
        var saved = ApplicationFulfilmentPlanning.inspect(application(allocation(1, A, first), allocation(2, A, second)), List.of());
        Map<String, Long> capacities = invalid.equals("missing-capacity") ? Map.of()
            : Map.of(A, invalid.equals("zero-capacity") ? 0L : 2L);

        conflict("申请", () -> ApplicationFulfilmentPlanning.regroup(saved, capacities));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 1})
    void invalidOrDuplicateAllocationNumbersCannotBePlanned(int secondNumber) {
        var application = application(allocation(1, A, hint("one", "2026-11-01")),
            allocation(secondNumber, A, hint("two", "2026-11-02")));

        conflict("分项编号无效或重复", () -> ApplicationFulfilmentPlanning.inspect(application, List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "application", "design", "command", "item", "missing-source", "missing-name"})
    void invalidRealCardSourceCannotTurnAPreallocatedItemIntoACreatedOne(String invalid) {
        var plan = allocation(1, A, hint("one", "2026-11-01"));
        var application = application(plan);
        var card = card(plan, "card-one");
        var original = card.getApplicationSource();
        if (invalid.equals("scope") || invalid.equals("design")) {
            var old = card.getSpec();
            card.setSpec(new Card.Spec(invalid.equals("scope") ? "instance-b" : SCOPE,
                invalid.equals("design") ? B : A, old.designName(), old.qsoSnapshots(), old.stage(),
                old.released(), old.deleted(), old.release(), old.deletion(), old.createdBy(), old.createdAt(),
                old.updatedBy(), old.updatedAt()));
        } else if (invalid.equals("missing-source")) {
            card.setApplicationSource(null);
        } else if (invalid.equals("missing-name")) {
            card.getMetadata().setName(null);
        } else {
            card.setApplicationSource(new Card.ApplicationSource(invalid.equals("application") ? "other" : ID,
                invalid.equals("command") ? "other" : original.commandId(), invalid.equals("item") ? 2 : 1));
        }

        conflict("已建卡", () -> ApplicationFulfilmentPlanning.inspect(application, List.of(card)));
    }

    @Test
    void duplicateHistoricalCardsForOneItemAreRejectedEvenWhenOneHasBeenReleased() {
        var plan = allocation(1, A, hint("one", "2026-11-01"));
        var released = card(plan, "released-card");
        released.setSpec(released.getSpec().releasedBy("operator", Instant.EPOCH));

        conflict("多张真实卡片", () -> ApplicationFulfilmentPlanning.inspect(application(plan),
            List.of(card(plan, "current-card"), released)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "released", "deleted", "voided"})
    void realCardHistoryWithoutAnItemResultRemainsFixedForInterruptedResultRecovery(String state) {
        var first = allocation(1, A, hint("one", "2026-11-01"));
        var second = allocation(2, A, hint("two", "2026-11-02"));
        var card = card(first, "card-one");
        if (state.equals("released")) { card.setSpec(card.getSpec().releasedBy("operator", Instant.EPOCH)); }
        if (state.equals("deleted")) { card.setSpec(card.getSpec().deletedBy("operator", Instant.EPOCH)); }
        if (state.equals("voided")) { card.setVoiding(new Card.Voiding(1L, "已核实", "operator", Instant.EPOCH)); }
        var application = application(first, second);

        var saved = ApplicationFulfilmentPlanning.inspect(application, List.of(card));

        assertThat(saved.createdItems()).containsExactly(1);
        assertThat(saved.uncreated()).containsExactly(second);
        assertThat(application.getItemResults()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent-card", "different-card-id"})
    void createdResultsCannotSubstituteForCorrespondingRealCards(String invalid) {
        var first = allocation(1, A, hint("one", "2026-11-01"));
        var application = application(first);
        application.setItemResults(List.of(createdResult(1, "expected-card")));
        var cards = invalid.equals("absent-card") ? List.<Card>of() : List.of(card(first, "different-card"));

        conflict("对应真实卡片或卡片编号不一致", () -> ApplicationFulfilmentPlanning.inspect(application, cards));
    }

    @Test
    void endedResultsCannotReleaseAnItemThatHasARealCard() {
        var first = allocation(1, A, hint("one", "2026-11-01"));
        var application = application(first);
        application.setItemResults(List.of(endedResult(1)));

        conflict("仍有真实卡片", () -> ApplicationFulfilmentPlanning.inspect(application, List.of(card(first, "card-one"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown-number", "duplicate-number", "missing-state"})
    void inconsistentResultNumbersOrStatesAreRejected(String invalid) {
        var application = application(allocation(1, A, hint("one", "2026-11-01")));
        application.setItemResults(invalid.equals("duplicate-number") ? List.of(endedResult(1), endedResult(1))
            : invalid.equals("unknown-number") ? List.of(endedResult(2))
            : List.of(new ApplicationFulfilment.Result(1, null, null, null, null, null)));

        conflict("申请办理结果", () -> ApplicationFulfilmentPlanning.inspect(application, List.of()));
    }

    @Test
    void savedInspectionOwnsImmutableCopiesOfItsPlanAndFactSets() {
        var allocations = new ArrayList<>(List.of(allocation(1, A, hint("one", "2026-11-01"))));
        var created = new HashSet<>(Set.of(1));
        var ended = new HashSet<Integer>();
        var saved = new ApplicationFulfilmentPlanning.Saved(allocations, created, ended);
        allocations.clear();
        created.clear();
        ended.add(1);

        assertThat(saved.allocations()).hasSize(1);
        assertThat(saved.createdItems()).containsExactly(1);
        assertThat(saved.endedItems()).isEmpty();
        assertThatThrownBy(() -> saved.allocations().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    private static ApplicationAllocation allocation(int number, String design, QsoHint... qsos) {
        return new ApplicationAllocation(number, design, List.of(qsos));
    }

    private static QsoHint hint(String id, String date) {
        return new QsoHint(id, id + "-revision", "BI1ABC/P", "BG1ABC", date, "12:34:56", "CW", "20m", "14.050");
    }

    private static CardApplication application(ApplicationAllocation... allocations) {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(ID));
        value.setSpec(new CardApplication.Spec(SCOPE, CardApplication.Kind.QSL, "BI1ABC/P", "BG1ABC", Instant.EPOCH,
            List.of(), new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("收件人", null, "完整地址", null, null, null), null, null), null, null, "digest"));
        value.setState(CardApplication.State.APPROVED);
        value.setAllocations(List.of(allocations));
        return value;
    }

    private static Card card(ApplicationAllocation plan, String cardId) {
        var value = new Card();
        value.setMetadata(RequestIdentity.metadata(cardId));
        value.setSpec(new Card.Spec(SCOPE, plan.cardDesignId(), "卡款", List.of(), Card.Stage.CREATION,
            false, false, null, null, null, null, null, null));
        value.setApplicationSource(new Card.ApplicationSource(ID, plan.commandId(ID), plan.number()));
        return value;
    }

    private static ApplicationFulfilment.Result createdResult(int number, String cardId) {
        return new ApplicationFulfilment.Result(number, ItemState.CREATED, cardId, null, null, null);
    }

    private static ApplicationFulfilment.Result endedResult(int number) {
        return new ApplicationFulfilment.Result(number, ItemState.ENDED, null, "不再办理", "operator", Instant.EPOCH);
    }

    private static void conflict(String message, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
            assertThat(failure.getStatusCode().value()).isEqualTo(409);
            assertThat(failure.getReason()).contains(message);
        });
    }
}
