package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.application.CardApplication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Unstructured;

class V2MigrationPreviewTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void combinesRealSplitsReservationsStockAndExplicitReceivedLinksWithoutCreatingTargetObjects() {
        var snapshot = sample();
        JsonNode before = JSON.valueToTree(snapshot.stream().map(Unstructured::getData).toList());

        var preview = plan(snapshot);

        assertThat(preview.issues()).isEmpty();
        assertThat(preview.counts()).isEqualTo(new V2MigrationPreview.Counts(1, 5, 4L, 1L, 1L, true));
        assertThat(preview.designRows()).extracting(V2MigrationPreview.DesignRow::cardVersion).containsExactly("B", "A");
        var a = preview.designRows().get(1);
        assertThat(a.stock()).isEqualTo(new V2StockReconciliation.Result(4L, 2, 1, 2L, 4L, 1L, null,
            V2StockReconciliation.Basis.SOURCE_TOTAL));
        var b = preview.designRows().getFirst();
        assertThat(b.stock()).isEqualTo(new V2StockReconciliation.Result(0L, 2, 0, 0L, 2L, 0L, null,
            V2StockReconciliation.Basis.RAISED_TO_OCCUPIED));
        assertThat(b.occupiedCards()).isEqualTo(2);
        assertThat(b.usages().qsl()).isTrue();
        assertThat(b.usages().eyeballOnline()).isFalse();
        assertThat(b.usages().eyeballOffline()).isTrue();
        assertThat(preview.physicalCards()).extracting(V2MigrationPreview.PhysicalCard::sourceCardId)
            .containsExactly("C-split", "C-split", "C-single", "C-made-blank");
        assertThat(preview.cardRows().stream().filter(row -> row.sourceId().equals("C-made-blank")).findFirst().orElseThrow().made()).isTrue();
        assertThat(preview.receivedLinks().getFirst().pendingReason()).isEqualTo(V2ReceivedLinkPlanning.PendingReason.CHOICE_REQUIRED);
        assertThat(preview.receivedLinks().getFirst().initialChoice()).isNull();
        var unique = preview.receivedLinks().get(1);
        assertThat(unique.initialChoice().cardId()).isEqualTo(unique.candidates().getFirst().previewKey());
        assertThat(unique.candidates().getFirst().sourceCardId()).isEqualTo("C-single");
        assertThat(preview.receivedLinks().get(2).nonPhysicalReferences()).containsExactly("C-suppressed");
        assertThat(preview.receivedLinks().get(2).candidates()).isEmpty();
        assertThat(preview.numbering().nextSequence()).isEqualTo(10);
        assertThat(preview.numbering().requiresHighWatermarkPreservation()).isTrue();
        assertThat(preview.applications()).extracting(row -> row.disposition().targetState())
            .containsExactly(CardApplication.State.APPROVED, CardApplication.State.COMPLETED);
        assertThat(preview.stationProfiles().getFirst().profile().recipient()).isEqualTo("收件人");
        assertThat(preview.stationCandidates().candidates().rigs()).containsExactly("Radio A");
        assertThat(preview.activityNames()).containsEntry("activity", "旧活动");
        assertThat(JSON.<JsonNode>valueToTree(preview).toString()).doesNotContain("secret-not-for-preview", "qrzComSecretName", "aiSecretName");
        assertThat(JSON.<JsonNode>valueToTree(snapshot.stream().map(Unstructured::getData).toList())).isEqualTo(before);
        assertThat(plan(snapshot)).isEqualTo(preview);
    }

    @Test
    void unknownCardStateCannotBeReportedAsZeroConsumptionOrIgnored() {
        var snapshot = new ArrayList<>(List.of(design("A", 20, 0, false),
            source("OfflineActivity", "activity", Map.of("activityName", "旧活动"), Map.of())));
        snapshot.add(source("CardRecord", "bad-card", Map.of("cardType", "EYEBALL", "sceneType", "EYEBALL",
            "cardVersion", "A", "offlineActivityName", "activity", "cardSent", false,
            "envelopePrinted", false, "receiptConfirmed", false), Map.of()));

        var preview = plan(snapshot);

        assertThat(preview.counts().classificationComplete()).isFalse();
        assertThat(preview.counts().physicalCards()).isNull();
        assertThat(preview.counts().ignoredCardRecords()).isNull();
        assertThat(preview.designRows().getFirst().occupiedCards()).isNull();
        assertThat(preview.designRows().getFirst().stock()).isNull();
        assertThat(preview.issues()).anySatisfy(issue -> {
            assertThat(issue.sourceId()).isEqualTo("bad-card");
            assertThat(issue.code()).isEqualTo("OFFLINE_ACTIVITY_CARD_STATE_REQUIRED");
        });
    }

    @Test
    void anUnresolvedApplicationMakesReservationsUnknownInsteadOfFreeingStock() {
        var preview = plan(List.of(design("A", 20, 0, false),
            application("request", "未识别结论", "", "A")));

        assertThat(preview.designRows().getFirst().occupiedCards()).isZero();
        assertThat(preview.designRows().getFirst().reservedCards()).isNull();
        assertThat(preview.designRows().getFirst().stock()).isNull();
        assertThat(preview.issues()).anyMatch(issue -> issue.sourceId().equals("request") && issue.code().equals("UNKNOWN_REVIEW_STATUS"));
    }

    @Test
    void missingExplicitRelationNeverFallsBackToTheOnlyOtherCandidate() {
        var preview = plan(List.of(design("A", 20, 0, false), card("C-single", "A", true, "BG1ABC", null),
            received("R0001-20261113", "C-single, missing-card")));

        var link = preview.receivedLinks().getFirst();
        assertThat(link.candidates()).hasSize(1);
        assertThat(link.initialChoice()).isNull();
        assertThat(link.issues()).extracting(V2MigrationPreview.Issue::code).containsExactly("CARD_REFERENCE_UNRESOLVED");
    }

    @Test
    void nonUuidVersionsUseStablePreviewKeysAndTrimmedRelationIdentityWhileKeepingTheDesignName() {
        var paddedDesign = source("StationCard", "design-version",
            Map.of("cardVersion", " 2021初版 ", "availableInventory", 10, "sortOrder", 0), Map.of());
        var snapshot = List.of(paddedDesign,
            card("C-source", " 2021初版 ", true, "BG1ABC", null), received("R0001-20261113", " C-source "));
        var preview = plan(snapshot);

        assertThat(preview.issues()).isEmpty();
        assertThat(preview.designRows().getFirst().cardVersion()).isEqualTo(" 2021初版 ");
        var split = preview.physicalCards().getFirst();
        assertThat(split.cardVersion()).isEqualTo("2021初版");
        assertThat(split.sourceCardId()).isEqualTo("C-source");
        assertThat(split.previewKey()).matches("v2-preview-card-[0-9a-f]{64}");
        assertThat(preview.receivedLinks().getFirst().initialChoice().cardId()).isEqualTo(split.previewKey());
        assertThat(plan(snapshot).physicalCards()).isEqualTo(preview.physicalCards());
    }

    @Test
    void duplicateSourceOrDesignCannotSilentlyChooseOneCopy() {
        var same = card("duplicate", "A", true, "BG1ABC", null);
        var duplicate = plan(List.of(design("A", 20, 0, false), same, same));
        assertThat(duplicate.counts().sourceCardRecords()).isEqualTo(2);
        assertThat(duplicate.counts().physicalCards()).isNull();
        assertThat(duplicate.designRows().getFirst().stock()).isNull();
        assertThat(duplicate.issues()).extracting(V2MigrationPreview.Issue::code).contains("DUPLICATE_SOURCE_IDENTITY");

        var otherDesign = source("StationCard", "other-design", Map.of("cardVersion", "A", "availableInventory", 20), Map.of());
        var conflicting = plan(List.of(design("A", 20, 0, false), otherDesign, card("C1", "A", true, "BG1ABC", null)));
        assertThat(conflicting.physicalCards()).isEmpty();
        assertThat(conflicting.issues()).extracting(V2MigrationPreview.Issue::code)
            .contains("DUPLICATE_DESIGN_VERSION", "CARD_DESIGN_UNRESOLVED");
    }

    @Test
    void duplicateReceiptSequenceAndInvalidSourceTypesRemainLocatedProblems() {
        var badQuantity = source("StationCard", "bad-design", Map.of("cardVersion", "A", "availableInventory", "20"), Map.of());
        var preview = plan(List.of(badQuantity, received("R1-20261113", ""), received("R0001-20261112", "")));

        assertThat(preview.numbering()).isNull();
        assertThat(preview.issues()).anySatisfy(issue -> {
            assertThat(issue.sourceId()).isEqualTo("bad-design");
            assertThat(issue.path()).isEqualTo("/spec/availableInventory");
            assertThat(issue.code()).isEqualTo("INVALID_INTEGER");
        }).anyMatch(issue -> issue.code().equals("DUPLICATE_SEQUENCE") && issue.sourceId().equals("R0001-20261112"));
    }

    private static V2MigrationPreview.Preview plan(List<Unstructured> values) {
        return V2MigrationPreview.plan(values, "Asia/Shanghai", "UTC");
    }

    private static List<Unstructured> sample() {
        return List.of(design("A", 4, 5, false), design("B", 0, 1, true),
            source("OfflineActivity", "activity", Map.of("activityName", "旧活动"), Map.of()),
            card("C-split", "A、B", true, "BG1ABC", "activity"),
            card("C-single", "A", true, "BG1ABC", "activity"),
            card("C-ignored", "A", false, "", "activity"),
            card("C-made-blank", "B", true, "", "activity"),
            source("CardRecord", "C-suppressed", Map.of("cardType", "QSO", "sceneType", "QSO",
                "cardVersion", "不发卡", "qsoRecordName", "Q-suppressed"), Map.of()),
            received("R0001-20261113", "C-split"), received("R0002-20261113", "C-single"),
            received("R0003-20261113", "C-suppressed"),
            application("pending", "已通过", "", "A"), application("historical", "已通过", "历史已创建卡片", "B"),
            source("QsoRecord", "Q1", Map.of(), Map.of()),
            source("StationProfile", "station", Map.of("myName", "收件人"), Map.of()),
            source("StationEquipment", "equipment", Map.of("rigName", "Radio A"), Map.of()),
            source("SystemSetting", "setting", Map.of("receiveRecordSequence", 9,
                "qrzComSecretName", "secret-not-for-preview", "aiSecretName", "secret-not-for-preview"), Map.of()));
    }

    private static Unstructured design(String version, long base, int order, boolean qslOnly) {
        return source("StationCard", "design-" + version, Map.of("cardVersion", version,
            "availableInventory", base, "sortOrder", order), Map.of("active", qslOnly));
    }

    private static Unstructured card(String id, String version, boolean made, String call, String activity) {
        var spec = new LinkedHashMap<String, Object>();
        spec.put("cardType", "EYEBALL"); spec.put("sceneType", "EYEBALL"); spec.put("cardVersion", version);
        spec.put("callSign", call); spec.put("cardIssued", made); spec.put("cardSent", false);
        spec.put("envelopePrinted", false); spec.put("receiptConfirmed", false);
        if (activity != null) { spec.put("offlineActivityName", activity); }
        return source("CardRecord", id, spec, Map.of());
    }

    private static Unstructured received(String id, String references) {
        return source("ReceiveRecord", id, Map.of("outboundCardNames", references), Map.of());
    }

    private static Unstructured application(String id, String review, String card, String version) {
        return source("ExchangeRequest", id, Map.of("sceneType", "ONLINE_EYEBALL", "callSign", "BG9APP", "cardVersion", version),
            Map.of("reviewStatus", review, "cardCreated", false, "createdCardRecordName", card));
    }

    private static Unstructured source(String kind, String id, Map<String, ?> spec, Map<String, ?> status) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind); data.put("metadata", Map.of("name", id));
        data.put("spec", new LinkedHashMap<>(spec)); data.put("status", new LinkedHashMap<>(status));
        return new Unstructured(data);
    }
}
