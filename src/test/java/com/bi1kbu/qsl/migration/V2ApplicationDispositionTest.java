package com.bi1kbu.qsl.migration;

import static com.bi1kbu.qsl.application.CardApplication.State.APPROVED;
import static com.bi1kbu.qsl.application.CardApplication.State.COMPLETED;
import static com.bi1kbu.qsl.application.CardApplication.State.PENDING;
import static com.bi1kbu.qsl.application.CardApplication.State.REJECTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;

class V2ApplicationDispositionTest {
    @Test
    void historicalQsoSceneKeepsConfirmedCompletionAndRejectionWithoutAddingWork() {
        var completed = exchange("EX1", "已通过", false, "历史已创建卡片", "A");
        var rejected = exchange("EX2", "已拒绝", false, "", "A");
        spec(completed).put("sceneType", "QSO");
        spec(rejected).put("sceneType", "QSO");

        var plan = plan(completed, rejected);

        assertThat(plan.entries()).extracting(V2ApplicationDisposition.Entry::reviewState)
            .containsExactly(APPROVED, REJECTED);
        assertThat(plan.entries()).extracting(V2ApplicationDisposition.Entry::targetState)
            .containsExactly(COMPLETED, REJECTED);
        assertThat(plan.entries()).allSatisfy(entry -> {
            assertThat(entry.cardBindings()).isEmpty();
            assertThat(entry.uncreatedItems()).isEmpty();
            assertThat(entry.problems()).isEmpty();
        });
        assertThat(plan.sourceIssues()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void confirmedHistoryDeclarationCompletesWithoutBindingCandidatesOrAddingWork(int candidateCount) {
        var sources = new ArrayList<Unstructured>();
        sources.add(exchange("EX1", "已通过", false, "历史已创建卡片", "B,A"));
        for (int i = 0; i < candidateCount; i++) {
            sources.add(card("C" + i, "EYEBALL", "ONLINE_EYEBALL", "B,A", ""));
        }

        var plan = V2ApplicationDisposition.plan(V2ApplicationInspection.inspect(sources));

        var entry = plan.entries().getFirst();
        assertThat(entry.reviewState()).isEqualTo(APPROVED);
        assertThat(entry.targetState()).isEqualTo(COMPLETED);
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(entry.problems()).isEmpty();
        assertThat(plan.sourceIssues()).isEmpty();
    }

    @Test
    void explicitMultiVersionCardCompletesAndSplitsOnlyItsOriginalVersionsInOrder() {
        var entry = plan(exchange("EX1", "已通过", true, "C1", "B、A、B、a"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A,B,a", "")).entries().getFirst();

        assertThat(entry.targetState()).isEqualTo(COMPLETED);
        assertThat(entry.cardBindings()).containsExactly(
            new V2ApplicationDisposition.CardBinding("C1", null, "B"),
            new V2ApplicationDisposition.CardBinding("C1", null, "A"),
            new V2ApplicationDisposition.CardBinding("C1", null, "a"));
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(entry.problems()).isEmpty();
    }

    @Test
    void explicitlyUncreatedEyeballApplicationRemainsApprovedAndDoesNotBindSimilarPastCards() {
        var entry = plan(exchange("EX1", "已通过", false, "", " B , A , B , a "),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A,B,a", "")).entries().getFirst();

        assertThat(entry.targetState()).isEqualTo(APPROVED);
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).containsExactly(
            new V2ApplicationDisposition.UncreatedItem(null, "B"),
            new V2ApplicationDisposition.UncreatedItem(null, "A"),
            new V2ApplicationDisposition.UncreatedItem(null, "a"));
        assertThat(entry.problems()).isEmpty();
    }

    @Test
    void pendingAndRejectedDecisionsRemainDistinctAndRejectedHasNoWork() {
        var entries = plan(exchange("EX1", "待审核", false, "", "A"),
            exchange("EX2", "已拒绝", false, "", "A")).entries();

        assertThat(entries.getFirst().reviewState()).isEqualTo(PENDING);
        assertThat(entries.getFirst().targetState()).isEqualTo(PENDING);
        assertThat(entries.getFirst().uncreatedItems()).hasSize(1);
        assertThat(entries.getLast().reviewState()).isEqualTo(REJECTED);
        assertThat(entries.getLast().targetState()).isEqualTo(REJECTED);
        assertThat(entries.getLast().uncreatedItems()).isEmpty();
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.cardBindings()).isEmpty();
            assertThat(entry.problems()).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"已通过", "待审核"})
    void activeApplicationMissingCreationDeclarationNeverBecomesFalse(String review) {
        var source = exchange("EX1", review, false, "", "A");
        status(source).remove("cardCreated");

        var entry = plan(source).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("CREATION_DECLARATION_MISSING");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedApplicationNeedsNoCreationDeclarationAndKeepsItUnknown(boolean explicitNull) {
        var source = exchange("EX1", "已拒绝", false, "", "A");
        if (explicitNull) {
            status(source).put("cardCreated", null);
        } else {
            status(source).remove("cardCreated");
        }
        var json = new ObjectMapper();
        var before = json.valueToTree(source.getData());
        var inspection = V2ApplicationInspection.inspect(List.of(source));

        var plan = V2ApplicationDisposition.plan(inspection);

        assertThat(inspection.applications().getFirst().cardCreated()).isNull();
        var entry = plan.entries().getFirst();
        assertThat(entry.reviewState()).isEqualTo(REJECTED);
        assertThat(entry.targetState()).isEqualTo(REJECTED);
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(entry.problems()).isEmpty();
        assertThat(plan.sourceIssues()).isEmpty();
        var after = json.valueToTree(source.getData());
        assertThat(after).isEqualTo(before);
    }

    @Test
    void rejectedApplicationWithPositiveCreationDeclarationStillRequiresReview() {
        var entry = plan(exchange("EX1", "已拒绝", true, "", "A")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("REVIEW_CREATION_CONTRADICTION", "CARD_CREATED_WITHOUT_LINK");
    }

    @ParameterizedTest
    @ValueSource(strings = {"C1", "历史已创建卡片"})
    void rejectedApplicationWithReferenceAndUnknownCreationDeclarationStillRequiresReview(String reference) {
        var source = exchange("EX1", "已拒绝", false, reference, "A");
        status(source).remove("cardCreated");

        var entry = plan(source, card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", "")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("REVIEW_CREATION_CONTRADICTION");
    }

    @Test
    void trueCreationFlagWithoutALinkStillRequiresManualHandling() {
        var entry = plan(exchange("EX1", "已通过", true, "", "A")).entries().getFirst();

        assertThat(entry.reviewState()).isEqualTo(APPROVED);
        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("CARD_CREATED_WITHOUT_LINK");
    }

    @Test
    void missingRealReferenceIsNotReplacedByACandidateOrTurnedIntoNewWork() {
        var entry = plan(exchange("EX1", "已通过", true, "C-missing", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", "")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("CARD_REFERENCE_MISSING");
    }

    @Test
    void unknownReviewHasNoInventedTargetState() {
        var entry = plan(exchange("EX1", "future-state", false, "", "A")).entries().getFirst();

        assertThat(entry.reviewState()).isNull();
        assertThat(entry.targetState()).isNull();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("UNKNOWN_REVIEW_STATUS");
    }

    @Test
    void competingExplicitClaimsAreNotCompletedOrBound() {
        var entries = plan(exchange("EX1", "已通过", true, "C1", "A"),
            exchange("EX2", "已通过", true, "C1", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", "")).entries();

        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.targetState()).isNull();
            assertThat(entry.cardBindings()).isEmpty();
            assertThat(entry.uncreatedItems()).isEmpty();
            assertThat(problemCodes(entry)).contains("CARD_LINK_COMPETITION");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"待审核", "已拒绝"})
    void pendingOrRejectedReviewCannotOverrideAHistoryCreatedDeclaration(String review) {
        var entry = plan(exchange("EX1", review, false, "历史已创建卡片", "A")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("REVIEW_CREATION_CONTRADICTION");
    }

    @Test
    void contradictoryFalseFlagDoesNotSilentlyOverrideAnExplicitCard() {
        var entry = plan(exchange("EX1", "已通过", false, "C1", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", "")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("CARD_CREATION_FLAG_CONTRADICTION");
    }

    @Test
    void fullySuccessfulQslApplicationKeepsSeparateExistingCardsEvenWithTheSameVersion() {
        var entry = plan(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A"), item("Q2", "A")),
            List.of(result("Q1", "A", "C1", "成功"), result("Q2", "A", "C2", "成功"))),
            card("C1", "QSO", "QSO", "A", "Q1"), card("C2", "QSO", "QSO", "A", "Q2"))
            .entries().getFirst();

        assertThat(entry.reviewState()).isEqualTo(APPROVED);
        assertThat(entry.targetState()).isEqualTo(COMPLETED);
        assertThat(entry.cardBindings()).containsExactly(
            new V2ApplicationDisposition.CardBinding("C1", "Q1", "A"),
            new V2ApplicationDisposition.CardBinding("C2", "Q2", "A"));
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(entry.problems()).isEmpty();
    }

    @Test
    void partiallyCompletedQslKeepsSuccessAndOnlyLeavesFailedAndUnattemptedItemsForLater() {
        var entry = plan(qsl("QCR1", "通过", "部分失败",
            List.of(item("Q1", "A"), item("Q2", "B"), item("Q3", "C")),
            List.of(result("Q1", "A", "C1", "成功"), result("Q2", "B", "", "失败"))),
            card("C1", "QSO", "QSO", "A", "Q1")).entries().getFirst();

        assertThat(entry.targetState()).isEqualTo(APPROVED);
        assertThat(entry.cardBindings()).containsExactly(new V2ApplicationDisposition.CardBinding("C1", "Q1", "A"));
        assertThat(entry.uncreatedItems()).containsExactly(
            new V2ApplicationDisposition.UncreatedItem("Q2", "B"),
            new V2ApplicationDisposition.UncreatedItem("Q3", "C"));
        assertThat(entry.problems()).isEmpty();
    }

    @Test
    void failedQslItemRemainsUncreatedAndIsNotFalselyEnded() {
        var entry = plan(qsl("QCR1", "通过", "部分失败", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "", "失败")))).entries().getFirst();

        assertThat(entry.targetState()).isEqualTo(APPROVED);
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).containsExactly(new V2ApplicationDisposition.UncreatedItem("Q1", "A"));
        assertThat(entry.problems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "unattempted"})
    void qslItemWithAnExistingCandidateCannotBeProvenUncreated(String mode) {
        var results = mode.equals("failed") ? List.of(result("Q1", "A", "", "失败"))
            : List.<Map<String, String>>of();
        var entry = plan(qsl("QCR1", "通过", "部分失败", List.of(item("Q1", "A")), results),
            card("C1", "QSO", "QSO", "A", "Q1")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).containsExactly("UNCREATED_QSO_HAS_CARD_CANDIDATE");
    }

    @Test
    void successfulQslResultWithoutReferenceCannotBecomeANewItem() {
        var entry = plan(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "", "成功")))).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).isEmpty();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("QSL_SUCCESS_WITHOUT_CARD");
    }

    @Test
    void missingQslCardKeepsOtherSuccessButDoesNotMakeTheApplicationCompleted() {
        var entry = plan(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A"), item("Q2", "B")),
            List.of(result("Q1", "A", "C1", "成功"), result("Q2", "B", "C-missing", "成功"))),
            card("C1", "QSO", "QSO", "A", "Q1")).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.cardBindings()).containsExactly(new V2ApplicationDisposition.CardBinding("C1", "Q1", "A"));
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("CARD_REFERENCE_MISSING");
    }

    @Test
    void acceptingPartialFailuresDoesNotDiscardUnknownQslItemStateProblems() {
        var entry = plan(qsl("QCR1", "通过", "部分失败", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "", "future-result")))).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(entry.uncreatedItems()).isEmpty();
        assertThat(problemCodes(entry)).contains("UNKNOWN_ITEM_CREATION_STATUS");
    }

    @Test
    void acceptingPartialFailuresDoesNotDiscardUnknownSummaryProblems() {
        var entry = plan(qsl("QCR1", "通过", "future-summary", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "", "失败")))).entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(problemCodes(entry)).contains("UNKNOWN_CARD_CREATION_STATUS");
    }

    @Test
    void qslPendingAndRejectedRemainUnreviewedAndRejectedWithoutInventingWorkForRejection() {
        var entries = plan(qsl("QCR1", "待处理", "未创建", List.of(item("Q1", "A")), List.of()),
            qsl("QCR2", "拒绝", "未创建", List.of(item("Q2", "A")), List.of())).entries();

        assertThat(entries.getFirst().targetState()).isEqualTo(PENDING);
        assertThat(entries.getFirst().uncreatedItems()).containsExactly(new V2ApplicationDisposition.UncreatedItem("Q1", "A"));
        assertThat(entries.getLast().targetState()).isEqualTo(REJECTED);
        assertThat(entries.getLast().uncreatedItems()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"待处理", "拒绝"})
    void qslPendingOrRejectedCannotDiscardExistingCreatedResults(String review) {
        var entry = plan(qsl("QCR1", review, "全部成功", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "C1", "成功"))), card("C1", "QSO", "QSO", "A", "Q1"))
            .entries().getFirst();

        assertThat(entry.targetState()).isNull();
        assertThat(problemCodes(entry)).contains("REVIEW_CREATION_CONTRADICTION");
    }

    @Test
    void nonApplicationSourceProblemsAreNotLostWhenNoEntryCanRepresentThem() {
        var plan = plan(exchange("EX1", "已拒绝", false, "", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "B", ""));

        assertThat(plan.entries().getFirst().targetState()).isEqualTo(REJECTED);
        assertThat(plan.sourceIssues()).extracting(V2ApplicationInspection.Issue::code)
            .containsExactly(V2ApplicationInspection.Code.DUPLICATE_SOURCE);
    }

    @Test
    void planningDoesNotChangeSourceEvidenceOrCopyPrivateReviewFields() {
        var source = exchange("EX1", "已通过", false, "历史已创建卡片", "A");
        status(source).put("reviewedBy", "synthetic-private-reviewer");
        status(source).put("reviewReason", "synthetic-private-reason");
        var json = new ObjectMapper();
        var before = json.valueToTree(source.getData());
        var inspection = V2ApplicationInspection.inspect(List.of(source));

        var plan = V2ApplicationDisposition.plan(inspection);

        assertThat(inspection.issues()).extracting(V2ApplicationInspection.Issue::code)
            .containsExactly(V2ApplicationInspection.Code.HISTORY_LINK_REQUIRES_REVIEW);
        assertThat(inspection.applications().getFirst().review().reviewedBy()).isEqualTo("synthetic-private-reviewer");
        assertThat(plan.toString()).doesNotContain("synthetic-private-reviewer", "synthetic-private-reason");
        var after = json.valueToTree(source.getData());
        assertThat(after).isEqualTo(before);
    }

    private static V2ApplicationDisposition.Plan plan(Unstructured... sources) {
        return V2ApplicationDisposition.plan(V2ApplicationInspection.inspect(List.of(sources)));
    }

    private static List<String> problemCodes(V2ApplicationDisposition.Entry entry) {
        return entry.problems().stream().map(V2ApplicationDisposition.Problem::code).toList();
    }

    private static Unstructured exchange(String name, String review, boolean created, String card, String versions) {
        return source("ExchangeRequest", name, Map.of("callSign", "BG0TST/P", "cardVersion", versions,
            "sceneType", "ONLINE_EYEBALL"),
            Map.of("reviewStatus", review, "cardCreated", created, "createdCardRecordName", card));
    }

    private static Unstructured card(String name, String type, String scene, String versions, String qso) {
        return source("CardRecord", name, Map.of("callSign", "BG0TST/P", "cardType", type,
            "sceneType", scene, "cardVersion", versions, "qsoRecordName", qso), Map.of());
    }

    private static Unstructured qsl(String name, String review, String creation,
        List<Map<String, String>> items, List<Map<String, String>> results) {
        return source("QslCardRequest", name, Map.of("callSign", "BG0TST/P", "qsoItems", items),
            Map.of("reviewStatus", review, "cardCreationStatus", creation, "createdCards", results));
    }

    private static Map<String, String> item(String qso, String version) {
        return Map.of("qsoRecordName", qso, "cardVersion", version);
    }

    private static Map<String, String> result(String qso, String version, String card, String state) {
        return Map.of("qsoRecordName", qso, "cardVersion", version, "cardRecordName", card, "creationStatus", state);
    }

    private static Unstructured source(String kind, String name, Map<String, ?> spec, Map<String, ?> status) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", Map.of("name", name));
        data.put("spec", new LinkedHashMap<>(spec));
        data.put("status", new LinkedHashMap<>(status));
        return new Unstructured(data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(Unstructured source) {
        return (Map<String, Object>) source.getData().get("spec");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(Unstructured source) {
        return (Map<String, Object>) source.getData().get("status");
    }
}
