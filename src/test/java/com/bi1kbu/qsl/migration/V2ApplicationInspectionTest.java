package com.bi1kbu.qsl.migration;

import static com.bi1kbu.qsl.migration.V2ApplicationInspection.Code.*;
import static com.bi1kbu.qsl.migration.V2ApplicationInspection.LinkState.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;

class V2ApplicationInspectionTest {
    @ParameterizedTest
    @ValueSource(strings = {"ONLINE_EYEBALL", "QSO"})
    void preservesOriginalReviewAndChecksAnExplicitMultiVersionCardWithoutChangingSources(String scene) {
        var application = exchange("EX1", "已通过", true, "C1", "A， B");
        spec(application).put("sceneType", scene);
        var originalReview = new LinkedHashMap<>(status(application));
        originalReview.put("reviewReason", " 原审核原因\n保留 ");
        originalReview.put("reviewedBy", "synthetic-reviewer");
        originalReview.put("reviewedAt", "2026-01-02 03:04:05");
        application.getData().put("status", originalReview);
        var card = card("C1", "EYEBALL", "ONLINE_EYEBALL", "B;A", "");
        var snapshot = List.of(application, card);
        var json = new ObjectMapper();
        var before = json.valueToTree(snapshot.stream().map(Unstructured::getData).toList());

        var report = V2ApplicationInspection.inspect(snapshot);

        assertThat(report.issues()).isEmpty();
        var inspected = report.applications().getFirst();
        assertThat(inspected.review().status()).isEqualTo("已通过");
        assertThat(inspected.review().reason()).isEqualTo(" 原审核原因\n保留 ");
        assertThat(inspected.review().reviewedBy()).isEqualTo("synthetic-reviewer");
        assertThat(inspected.review().reviewedAt()).isEqualTo("2026-01-02 03:04:05");
        assertThat(inspected.associations().getFirst().state()).isEqualTo(EXPLICIT_MATCH);
        assertThat(inspected.associations().getFirst().cardVersions()).isEqualTo("A， B");
        assertThat(inspected.toString()).doesNotContain("synthetic-reviewer", "原审核原因");
        var after = json.valueToTree(snapshot.stream().map(Unstructured::getData).toList());
        assertThat(after).isEqualTo(before);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"OFFLINE_EYEBALL", "EYEBALL", "SWL", "future-scene"})
    void unsupportedExchangeScenesRemainBlocked(String scene) {
        var application = exchange("EX1", "已拒绝", false, "", "A");
        spec(application).put("sceneType", scene);

        var report = inspect(application);

        assertThat(codes(report)).containsExactly(APPLICATION_SCENE_MISMATCH);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QSO", "EYEBALL"})
    void historicalQsoApplicationSceneDoesNotAcceptACardWithQsoScene(String cardType) {
        var application = exchange("EX1", "已通过", true, "C1", "A");
        spec(application).put("sceneType", "QSO");

        var report = inspect(application, card("C1", cardType, "QSO", "A", "Q1"));

        assertThat(codes(report)).containsExactly(CARD_LINK_MISMATCH);
        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
        assertThat(firstLink(report).candidateCardNames()).isEmpty();
    }

    @Test
    void historyCreatedPlaceholderNeverBecomesAnUncreatedApplicationOrAutomaticLink() {
        var report = inspect(exchange("EX1", "已通过", false, "历史已创建卡片", "A,B"),
            card("C2", "EYEBALL", "ONLINE_EYEBALL", "A,B", ""),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "B,A", ""));

        var link = firstLink(report);
        assertThat(link.state()).isEqualTo(HISTORY_CREATED_PLACEHOLDER);
        assertThat(link.declaredCardName()).isEqualTo("历史已创建卡片");
        assertThat(link.candidateCardNames()).containsExactly("C1", "C2");
        assertThat(codes(report)).containsExactly(HISTORY_LINK_REQUIRES_REVIEW);
        assertThat(report.applications().getFirst().cardCreated()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {" A , B , A ", "A，B", "A、B", "A;B", "A；B"})
    void splitsOnlyTheOldConsoleDelimitersAndDeduplicatesExactNames(String versions) {
        var report = inspect(exchange("EX1", "已通过", true, "C1", versions),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "B,A", ""));

        assertThat(report.issues()).isEmpty();
        assertThat(firstLink(report).state()).isEqualTo(EXPLICIT_MATCH);
    }

    @Test
    void differentlyCasedVersionsRemainDistinctInExplicitLinksAndCandidates() {
        var report = inspect(exchange("EX1", "已通过", true, "C1", "DesignA,designa"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "DesignA", ""),
            card("C2", "EYEBALL", "ONLINE_EYEBALL", "DesignA,designa", ""));

        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C2");
        assertThat(codes(report)).containsExactly(CARD_LINK_MISMATCH);
    }

    @Test
    void caseInsensitiveCallSignMatchingDoesNotChangeCardVersionIdentity() {
        var exact = card("C1", "EYEBALL", "ONLINE_EYEBALL", "DesignA", "");
        spec(exact).put("callSign", " bg0tst/p ");
        var report = inspect(exchange("EX1", "已通过", false, "", "DesignA"), exact,
            card("C2", "EYEBALL", "ONLINE_EYEBALL", "designa", ""));

        assertThat(firstLink(report).state()).isEqualTo(NO_EXPLICIT_LINK);
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C1");
        assertThat(codes(report)).containsExactly(APPROVED_LINK_UNRESOLVED);
    }

    @Test
    void spacesAndSlashesInsideAStoredCardNameAreNotSeparators() {
        var report = inspect(exchange("EX1", "已通过", true, "C1", "Field A/B"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "Field A/B", ""),
            card("C2", "EYEBALL", "ONLINE_EYEBALL", "Field,A/B", ""));

        assertThat(report.issues()).isEmpty();
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C1");
    }

    @Test
    void qslResultCannotReplaceTheRequestedVersionWithADifferentlyCasedName() {
        var report = inspect(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "DesignA")),
            List.of(result("Q1", "designa", "C1", "成功"))),
            card("C1", "QSO", "QSO", "designa", "Q1"));

        assertThat(codes(report)).containsExactly(QSL_RESULT_ITEM_MISMATCH);
        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
    }

    @Test
    void createdFlagWithoutReferenceIsOnlyAClaimEvenWhenOneCandidateExists() {
        var report = inspect(exchange("EX1", "已通过", true, "", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""));

        assertThat(firstLink(report).state()).isEqualTo(NO_EXPLICIT_LINK);
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C1");
        assertThat(codes(report)).contains(CARD_CREATED_WITHOUT_LINK, APPROVED_LINK_UNRESOLVED);
    }

    @Test
    void sameCallSignAndVersionsOnlyProvideCandidatesForAnApprovedApplicationWithoutEvidence() {
        var report = inspect(exchange("EX1", "已通过", false, "", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""));

        assertThat(firstLink(report).state()).isEqualTo(NO_EXPLICIT_LINK);
        assertThat(firstLink(report).declaredCardName()).isEmpty();
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C1");
        assertThat(codes(report)).containsExactly(APPROVED_LINK_UNRESOLVED);
    }

    @Test
    void absentCardCannotBeReplacedByAnotherCardWithMatchingFields() {
        var report = inspect(exchange("EX1", "已通过", true, "C-missing", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""));

        assertThat(firstLink(report).state()).isEqualTo(MISSING_CARD);
        assertThat(firstLink(report).declaredCardName()).isEqualTo("C-missing");
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C1");
        assertThat(codes(report)).containsExactly(CARD_REFERENCE_MISSING);
    }

    @Test
    void falseFlagAndActualCardReferenceAreReportedAsConflictingEvidence() {
        var report = inspect(exchange("EX1", "已通过", false, "C1", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""));

        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
        assertThat(codes(report)).containsExactly(CARD_CREATION_FLAG_CONTRADICTION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"callSign", "cardType", "sceneType", "cardVersion"})
    void explicitExchangeCardMustMatchAllAssociationFields(String field) {
        var card = card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", "");
        spec(card).put(field, "different");

        var report = inspect(exchange("EX1", "已通过", true, "C1", "A"), card);

        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
        assertThat(firstLink(report).candidateCardNames()).isEmpty();
        assertThat(codes(report)).contains(CARD_LINK_MISMATCH);
    }

    @Test
    void twoApplicationsCannotBothReceiveAnUncontestedExplicitLinkToTheSameCard() {
        var report = inspect(exchange("EX1", "已通过", true, "C1", "A"),
            exchange("EX2", "已通过", true, "C1", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""));

        assertThat(report.applications()).allSatisfy(application ->
            assertThat(application.associations().getFirst().state()).isEqualTo(CONFLICT));
        assertThat(codes(report)).containsExactly(CARD_LINK_COMPETITION, CARD_LINK_COMPETITION);
    }

    @Test
    void rejectedHistoryIsRetainedWithoutCreatingAWorkItem() {
        var report = inspect(exchange("EX1", "已拒绝", false, "", "A,B"));

        assertThat(report.issues()).isEmpty();
        assertThat(report.applications().getFirst().review().status()).isEqualTo("已拒绝");
        assertThat(firstLink(report).state()).isEqualTo(NO_EXPLICIT_LINK);
    }

    @Test
    void rejectedApplicationClaimingACardHasAnExplicitReviewConflict() {
        var report = inspect(exchange("EX1", "已拒绝", true, "C1", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""));

        assertThat(codes(report)).contains(REVIEW_CREATION_CONTRADICTION);
        assertThat(report.applications().getFirst().review().status()).isEqualTo("已拒绝");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "已结束", "通过"})
    void unknownExchangeReviewStatusIsRetainedAndBlockedInsteadOfConverted(String review) {
        var report = inspect(exchange("EX1", review, false, "", "A"));

        assertThat(report.applications().getFirst().review().status()).isEqualTo(review);
        assertThat(codes(report)).contains(UNKNOWN_REVIEW_STATUS);
    }

    @Test
    void missingBooleanRemainsUnknownAndTextBooleanIsNotCoerced() {
        var missing = exchange("EX1", "待审核", false, "", "A");
        status(missing).remove("cardCreated");
        var malformed = exchange("EX2", "待审核", false, "", "A");
        status(malformed).put("cardCreated", "false");

        var report = inspect(missing, malformed);

        assertThat(report.applications()).allSatisfy(application -> assertThat(application.cardCreated()).isNull());
        assertThat(codes(report)).containsExactly(INVALID_FIELD_TYPE);
    }

    @Test
    void validatesQslRequestedItemResultAndActualCardTogether() {
        var report = inspect(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "C1", "成功"))), card("C1", "QSO", "QSO", "A", "Q1"));

        assertThat(report.issues()).isEmpty();
        assertThat(firstLink(report).state()).isEqualTo(EXPLICIT_MATCH);
        assertThat(firstLink(report).qsoRecordName()).isEqualTo("Q1");
        assertThat(firstLink(report).itemCreationStatus()).isEqualTo("成功");
        assertThat(report.applications().getFirst().cardCreationStatus()).isEqualTo("全部成功");
    }

    @ParameterizedTest
    @ValueSource(strings = {"qsoRecordName", "cardVersion"})
    void successfulQslResultMustBelongToTheRequestedQsoAndVersion(String field) {
        var changed = new LinkedHashMap<>(result("Q1", "A", "C1", "成功"));
        changed.put(field, "different");
        var report = inspect(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A")),
            List.of(changed)), card("C1", "QSO", "QSO", "A", "Q1"));

        assertThat(codes(report)).contains(QSL_RESULT_ITEM_MISMATCH, CARD_LINK_MISMATCH);
        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
    }

    @Test
    void matchingActualCardDoesNotValidateAResultForAnUnrequestedQso() {
        var report = inspect(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A")),
            List.of(result("Q2", "A", "C1", "成功"))), card("C1", "QSO", "QSO", "A", "Q2"));

        assertThat(codes(report)).contains(QSL_RESULT_ITEM_MISMATCH, APPROVED_LINK_UNRESOLVED);
        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
    }

    @Test
    void qslSuccessWithoutReferenceDoesNotBecomeCreatedFromItsCandidate() {
        var report = inspect(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "", "成功"))), card("C1", "QSO", "QSO", "A", "Q1"));

        assertThat(codes(report)).contains(QSL_SUCCESS_WITHOUT_CARD);
        assertThat(firstLink(report).state()).isEqualTo(NO_EXPLICIT_LINK);
        assertThat(firstLink(report).candidateCardNames()).containsExactly("C1");
    }

    @Test
    void qslPartialFailureAndAbsentResultRemainUnresolved() {
        var report = inspect(qsl("QCR1", "通过", "部分失败", List.of(item("Q1", "A"), item("Q2", "B")),
            List.of(result("Q1", "A", "", "失败"))));

        assertThat(codes(report)).containsExactly(QSL_RESULT_UNRESOLVED, APPROVED_LINK_UNRESOLVED);
        assertThat(report.applications().getFirst().associations()).hasSize(2)
            .allSatisfy(link -> assertThat(link.state()).isEqualTo(NO_EXPLICIT_LINK));
    }

    @Test
    void failureWithAnExistingMatchingCardIsStillAConflict() {
        var report = inspect(qsl("QCR1", "通过", "部分失败", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "C1", "失败"))), card("C1", "QSO", "QSO", "A", "Q1"));

        assertThat(codes(report)).contains(QSL_RESULT_UNRESOLVED, QSL_RESULT_CARD_CONTRADICTION);
        assertThat(firstLink(report).state()).isEqualTo(CONFLICT);
    }

    @Test
    void qslSuccessSummaryCannotHideAMissingItemResult() {
        var report = inspect(qsl("QCR1", "通过", "全部成功", List.of(item("Q1", "A")), List.of()));

        assertThat(codes(report)).contains(APPROVED_LINK_UNRESOLVED, CARD_CREATION_SUMMARY_CONTRADICTION);
    }

    @Test
    void duplicateQslItemsAndResultsAreBlocked() {
        var report = inspect(qsl("QCR1", "通过", "全部成功",
            List.of(item("Q1", "A"), item("Q1", "A")),
            List.of(result("Q1", "A", "C1", "成功"), result("Q1", "A", "C1", "成功"))),
            card("C1", "QSO", "QSO", "A", "Q1"));

        assertThat(codes(report)).contains(DUPLICATE_QSO_ITEM, DUPLICATE_QSO_RESULT);
    }

    @Test
    void unknownQslStatesAreNotTranslatedIntoSuccessOrPending() {
        var report = inspect(qsl("QCR1", "已通过", "unknown-summary", List.of(item("Q1", "A")),
            List.of(result("Q1", "A", "", "unknown-item"))));

        assertThat(codes(report)).contains(UNKNOWN_REVIEW_STATUS, UNKNOWN_CARD_CREATION_STATUS,
            UNKNOWN_ITEM_CREATION_STATUS, QSL_RESULT_UNRESOLVED);
        assertThat(report.applications().getFirst().review().status()).isEqualTo("已通过");
        assertThat(report.applications().getFirst().cardCreationStatus()).isEqualTo("unknown-summary");
        assertThat(firstLink(report).itemCreationStatus()).isEqualTo("unknown-item");
    }

    @Test
    void pendingQslApplicationHasNoCreatedAssociation() {
        var report = inspect(qsl("QCR1", "待处理", "未创建", List.of(item("Q1", "A")), List.of()));

        assertThat(report.issues()).isEmpty();
        assertThat(firstLink(report).state()).isEqualTo(NO_EXPLICIT_LINK);
    }

    @Test
    void malformedListsAndEmptySelectionsAreReportedWithoutInventingDefaults() {
        var application = qsl("QCR1", "通过", "全部成功", List.of(), List.of());
        spec(application).put("qsoItems", "not-an-array");
        var report = inspect(application, exchange("EX1", "已通过", false, "", ""));

        assertThat(codes(report)).contains(INVALID_FIELD_TYPE, QSL_ITEMS_MISSING,
            CARD_CREATION_SUMMARY_CONTRADICTION, CARD_SELECTION_MISSING);
    }

    @Test
    void duplicateCardIdentityCannotSilentlyPickOneSource() {
        var report = inspect(exchange("EX1", "已通过", true, "C1", "A"),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "A", ""),
            card("C1", "EYEBALL", "ONLINE_EYEBALL", "B", ""));

        assertThat(codes(report)).contains(DUPLICATE_SOURCE, CARD_REFERENCE_MISSING);
        assertThat(firstLink(report).state()).isEqualTo(MISSING_CARD);
        assertThat(firstLink(report).candidateCardNames()).isEmpty();
    }

    @Test
    void wrongSourceGroupIsRejectedAndUnrelatedSourceKindsAreIgnored() {
        var application = exchange("EX1", "待审核", false, "", "A");
        application.getData().put("apiVersion", "qsl-management-v3.bi1kbu.com/v1alpha1");
        var unrelated = source("StationProfile", "station", Map.of("private", "synthetic"), Map.of());

        var report = inspect(application, unrelated);

        assertThat(report.applications()).isEmpty();
        assertThat(codes(report)).containsExactly(INVALID_SOURCE_IDENTITY);
    }

    private static V2ApplicationInspection.Report inspect(Unstructured... sources) {
        return V2ApplicationInspection.inspect(List.of(sources));
    }

    private static V2ApplicationInspection.Association firstLink(V2ApplicationInspection.Report report) {
        return report.applications().getFirst().associations().getFirst();
    }

    private static List<V2ApplicationInspection.Code> codes(V2ApplicationInspection.Report report) {
        return report.issues().stream().map(V2ApplicationInspection.Issue::code).toList();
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
        List<? extends Map<String, String>> items, List<? extends Map<String, String>> results) {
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
        data.put("metadata", new LinkedHashMap<>(Map.of("name", name)));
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
