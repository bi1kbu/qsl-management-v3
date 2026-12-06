package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.migration.V2ReceivedLinkPlanning.Candidate;
import com.bi1kbu.qsl.migration.V2ReceivedLinkPlanning.Choice;
import com.bi1kbu.qsl.migration.V2ReceivedLinkPlanning.PendingReason;
import com.bi1kbu.qsl.migration.V2ReceivedLinkPlanning.Problem;
import com.bi1kbu.qsl.migration.V2ReceivedLinkPlanning.ProblemCode;
import com.bi1kbu.qsl.migration.V2ReceivedLinkPlanning.Row;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class V2ReceivedLinkPlanningTest {
    private static final String SCOPE = "instance-a";
    private static final String A = "design-a";
    private static final String B = "design-b";
    private static final Candidate CARD_A = card("card-a", A);
    private static final Candidate CARD_B = card("card-b", B);

    @Test
    void reviewedMultipleCandidatesPreserveOnePhysicalItemAndRejectDuplicateEdges() {
        var multiple = Choice.multiple(List.of("card-a", "card-b"));
        var result = V2ReceivedLinkPlanning.initialize(SCOPE,
            List.of(row("received", multiple, CARD_A, CARD_B))).getFirst();
        assertThat(result.selection().selectedCardIds()).containsExactly("card-a", "card-b");
        assertThat(result.problems()).isEmpty();
        assertThat(result.pendingReason()).isNull();
        var duplicate = V2ReceivedLinkPlanning.initialize(SCOPE,
            List.of(row("received", Choice.multiple(List.of("card-a", "card-a")), CARD_A))).getFirst();
        assertThat(duplicate.problems()).containsExactly(new Problem(ProblemCode.DUPLICATE_SELECTION, "card-a"));
    }

    @Test
    void publishedSingleChoiceAndNewMultipleChoiceDeserializeWithoutGuessing() throws Exception {
        var mapper = run.halo.app.infra.utils.JsonUtils.mapper();
        assertThat(mapper.readValue("{\"cardId\":\"card-a\"}", Choice.class).selectedCardIds()).containsExactly("card-a");
        assertThat(mapper.readValue("{\"cardId\":null}", Choice.class).selectedCardIds()).isEmpty();
        assertThat(mapper.readValue("{\"cardIds\":[\"card-a\",\"card-b\"]}", Choice.class).selectedCardIds())
            .containsExactly("card-a", "card-b");
        assertThatThrownBy(() -> new Choice("card-a", List.of("card-b")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void initializationPreservesOnlyARealUniqueOriginalLinkAndNeverSplitsTheReceivedItem() {
        var rows = List.of(row("unique", null, CARD_A), row("split", null, CARD_A, CARD_B), row("nonphysical", null));

        var result = V2ReceivedLinkPlanning.initialize(SCOPE, rows);

        assertThat(result).extracting(V2ReceivedLinkPlanning.Result::receivedId)
            .containsExactly("unique", "split", "nonphysical");
        assertThat(result.get(0).selection()).isEqualTo(new Choice("card-a"));
        assertThat(result.get(0).pendingReason()).isNull();
        assertThat(result.get(1).selection()).isNull();
        assertThat(result.get(1).pendingReason()).isEqualTo(PendingReason.CHOICE_REQUIRED);
        assertThat(result.get(2).selection()).isNull();
        assertThat(result.get(2).pendingReason()).isNull();
        assertThat(result).allSatisfy(value -> assertThat(value.problems()).isEmpty());
        assertThat(rows).allSatisfy(value -> assertThat(value.selection()).isNull());
    }

    @Test
    void shortcutUsesOldSortOrderRatherThanCandidateOrderOrCardIdentifier() {
        var rows = List.of(row("received", null, CARD_A, CARD_B));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(A, 20, B, 10), Set.of("received"));

        assertThat(result.getFirst().selection()).isEqualTo(new Choice("card-b"));
        assertThat(result.getFirst().pendingReason()).isNull();
        assertThat(result.getFirst().problems()).isEmpty();
        assertThat(V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(A, 0, B, 10), Set.of("received"))
            .getFirst().selection()).isEqualTo(new Choice("card-a"));
    }

    @Test
    void shortcutChangesOnlyCheckedUndecidedRowsAndPreservesManualChoicesAndExplicitNoLink() {
        var manual = new Choice("card-b");
        var noLink = new Choice(null);
        var rows = List.of(row("checked", null, CARD_A, CARD_B), row("unchecked", null, CARD_A, CARD_B),
            row("unchecked-unique", null, CARD_A), row("manual", manual, CARD_A, CARD_B),
            row("no-link", noLink, CARD_A, CARD_B));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(A, 0, B, 1),
            Set.of("checked", "manual", "no-link"));

        assertThat(result.get(0).selection()).isEqualTo(new Choice("card-a"));
        assertThat(result.get(1).selection()).isNull();
        assertThat(result.get(2).selection()).isNull();
        assertThat(result.get(3).selection()).isEqualTo(manual);
        assertThat(result.get(4).selection()).isEqualTo(noLink);
        assertThat(result.get(3).pendingReason()).isNull();
        assertThat(result.get(4).pendingReason()).isNull();
        assertThat(result).allSatisfy(value -> assertThat(value.problems()).isEmpty());
    }

    @Test
    void initializationDoesNotReplaceAConfirmedNoLinkEvenWhenThereIsOnlyOneCandidate() {
        var noLink = new Choice(null);

        var result = V2ReceivedLinkPlanning.initialize(SCOPE, List.of(row("received", noLink, CARD_A)));

        assertThat(result.getFirst().selection()).isEqualTo(noLink);
        assertThat(result.getFirst().pendingReason()).isNull();
        assertThat(result.getFirst().problems()).isEmpty();
    }

    @Test
    void multipleCardsInTheFirstDesignRemainUndecidedInsteadOfFallingBackToAnotherDesign() {
        var rows = List.of(row("received", null, card("later-design-unique", B),
            card("first-design-second-card", A), card("first-design-first-card", A)));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(A, 1, B, 2), Set.of("received"));

        assertThat(result.getFirst().selection()).isNull();
        assertThat(result.getFirst().pendingReason()).isEqualTo(PendingReason.FIRST_CARD_AMBIGUOUS);
        assertThat(result.getFirst().problems()).isEmpty();
    }

    @Test
    void differentDesignsWithTheSameFirstRankDoNotAcquireAnImplicitTiebreaker() {
        var rows = List.of(row("received", null, CARD_B, CARD_A));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(A, 10, B, 10), Set.of("received"));

        assertThat(result.getFirst().selection()).isNull();
        assertThat(result.getFirst().pendingReason()).isEqualTo(PendingReason.FIRST_DESIGNS_TIED);
        assertThat(result.getFirst().problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anUnknownDesignOrderCannotSilentlyDiscardAPossiblyEarlierCandidate(boolean explicitNull) {
        var order = new HashMap<String, Integer>();
        order.put(A, 1);
        if (explicitNull) { order.put(B, null); }

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row("received", null, CARD_A, CARD_B)),
            order, Set.of("received"));

        assertThat(result.getFirst().selection()).isNull();
        assertThat(result.getFirst().pendingReason()).isEqualTo(PendingReason.DESIGN_ORDER_MISSING);
        assertThat(result.getFirst().problems()).isEmpty();
    }

    @Test
    void confirmedManualChoicesDoNotNeedASortOrderToRemainSelected() {
        var selected = new Choice("card-b");

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row("received", selected, CARD_A, CARD_B)),
            Map.of(), Set.of("received"));

        assertThat(result.getFirst().selection()).isEqualTo(selected);
        assertThat(result.getFirst().pendingReason()).isNull();
        assertThat(result.getFirst().problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"received", "candidate"})
    void crossInstanceDataIsReportedWithoutAutoSelectingAnotherCandidate(String foreign) {
        var candidate = foreign.equals("candidate") ? new Candidate("instance-b", "card-b", B) : CARD_B;
        var row = new Row("received", foreign.equals("received") ? "instance-b" : SCOPE,
            List.of(CARD_A, candidate), null);

        var initialized = V2ReceivedLinkPlanning.initialize(SCOPE, List.of(row)).getFirst();
        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row), Map.of(A, 0, B, 1), Set.of("received")).getFirst();

        assertThat(result.selection()).isNull();
        assertThat(result.pendingReason()).isNull();
        assertThat(result.problems()).containsExactly(new Problem(ProblemCode.CROSS_INSTANCE,
            foreign.equals("candidate") ? "card-b" : null));
        assertThat(initialized.problems()).isEqualTo(result.problems());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicateTargetCardCandidatesAreProblemsRatherThanSilentDeduplication(boolean anotherDesign) {
        var row = row("received", null, CARD_A, card("card-a", anotherDesign ? B : A));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row), Map.of(A, 0, B, 1), Set.of("received")).getFirst();

        assertThat(result.selection()).isNull();
        assertThat(result.problems()).containsExactly(new Problem(ProblemCode.DUPLICATE_CANDIDATE, "card-a"));
    }

    @Test
    void anExistingChoiceOutsideTheCandidatesRemainsVisibleAsAProblemAndIsNeverOverwritten() {
        var selection = new Choice("no-longer-a-candidate");
        var row = row("received", selection, CARD_A, CARD_B);

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row), Map.of(A, 0, B, 1), Set.of("received")).getFirst();

        assertThat(result.selection()).isEqualTo(selection);
        assertThat(result.pendingReason()).isNull();
        assertThat(result.problems()).containsExactly(new Problem(ProblemCode.SELECTION_NOT_CANDIDATE, selection.cardId()));
        assertThat(V2ReceivedLinkPlanning.initialize(SCOPE, List.of(row)).getFirst()).isEqualTo(result);
    }

    @Test
    void duplicateReceivedRowsCannotProduceTwoDecisionsForOnePhysicalItem() {
        var rows = List.of(row("received", null, CARD_A), row("received", null, CARD_B));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(A, 0, B, 1), Set.of("received"));

        assertThat(result).hasSize(2).allSatisfy(value -> {
            assertThat(value.selection()).isNull();
            assertThat(value.problems()).containsExactly(new Problem(ProblemCode.DUPLICATE_RECEIVED_ID, null));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"card-id", "design-id"})
    void incompleteCandidateIdentityCannotBeTreatedAsAPhysicalLink(String missing) {
        var candidate = card(missing.equals("card-id") ? " " : "card-a", missing.equals("design-id") ? null : A);

        var result = V2ReceivedLinkPlanning.initialize(SCOPE, List.of(row("received", null, candidate))).getFirst();

        assertThat(result.selection()).isNull();
        assertThat(result.problems()).containsExactly(new Problem(ProblemCode.INVALID_CANDIDATE, candidate.cardId()));
    }

    @Test
    void nonphysicalOldRelationsNeedNeitherATargetLinkNorARepairToProceed() {
        var rows = List.of(row("no-card-record", null), row("confirmed-no-link", new Choice(null)));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, rows, Map.of(), Set.of("no-card-record", "confirmed-no-link"));

        assertThat(result.getFirst().selection()).isNull();
        assertThat(result.getLast().selection()).isEqualTo(new Choice(null));
        assertThat(result).allSatisfy(value -> {
            assertThat(value.problems()).isEmpty();
            assertThat(value.pendingReason()).isNull();
        });
    }

    @Test
    void planningDoesNotMutateExistingChoicesCandidatesOrTheSuppliedOrder() {
        var candidates = new ArrayList<>(List.of(CARD_B, CARD_A));
        var row = new Row("received", SCOPE, candidates, null);
        var order = new HashMap<>(Map.of(A, 0, B, 1));

        var result = V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row), order, Set.of("received"));

        assertThat(result.getFirst().selection()).isEqualTo(new Choice("card-a"));
        assertThat(row.selection()).isNull();
        assertThat(row.candidates()).containsExactly(CARD_B, CARD_A);
        assertThat(candidates).containsExactly(CARD_B, CARD_A);
        assertThat(order).containsExactlyInAnyOrderEntriesOf(Map.of(A, 0, B, 1));
    }

    @Test
    void staleCheckedRowsAndMissingScopeFailExplicitlyInsteadOfChangingOtherRows() {
        assertThatThrownBy(() -> V2ReceivedLinkPlanning.chooseFirst(SCOPE, List.of(row("received", null, CARD_A)),
            Map.of(A, 0), Set.of("missing"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("勾选来物");
        assertThatThrownBy(() -> V2ReceivedLinkPlanning.initialize(" ", List.of()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("迁移目标实例");
        assertThat(V2ReceivedLinkPlanning.initialize(SCOPE, List.of())).isEmpty();
    }

    private static Candidate card(String id, String design) { return new Candidate(SCOPE, id, design); }

    private static Row row(String id, Choice selection, Candidate... candidates) {
        return new Row(id, SCOPE, List.of(candidates), selection);
    }
}
