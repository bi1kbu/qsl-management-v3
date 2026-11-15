package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2CardConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SOURCE_ID = "C0001";
    private static final Instant CREATED = Instant.parse("2026-11-12T00:05:59Z");

    @Test
    void qslUsesTheReviewedCurrentQsoSnapshotAndDesignImageWithoutChangingEitherSource() {
        var source = source(Map.of("cardType", "QSO", "sceneType", "QSO", "qsoRecordName", "old-qso",
            "cardDate", "malformed-old-card-copy", "cardTime", "old-copy", "cardIssued", true,
            "cardRemarks", " 原卡面留言\n第二行 "));
        JsonNode before = JSON.valueToTree(source.getData());
        var qso = qso();
        var design = design("design-a");
        var target = target(Map.of("A", new V2CardConversion.Destination("card-a", design)), Map.of("old-qso", qso));
        var card = V2CardConversion.convert(source, target).cards().getFirst().card();
        assertThat(card.type()).isEqualTo(Card.Type.QSL);
        assertThat(card.getSpec().qsoSnapshots()).containsExactly(new Card.QsoSnapshot("qso-target", "activity-target",
            qso.getSpec().fields(), "当前活动"));
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.MADE);
        assertThat(card.getProduction()).isEqualTo(new Card.Production(null, null, null));
        assertThat(card.getSpec().createdAt()).isEqualTo(CREATED);
        assertThat(card.getSpec().createdBy()).isNull();
        assertThat(card.getSpec().updatedAt()).isNull();
        assertThat(card.getSpec().updatedBy()).isNull();
        assertThat(card.getMetadata().getCreationTimestamp()).isNull();
        assertThat(card.getImage()).isEqualTo(new CardImage("image-a", "/upload/a.png"));
        assertThat(card.getNote()).isEqualTo(new Card.Note("卡面留言： 原卡面留言\n第二行 ", null, null));
        assertThat(card.getPendingAudit()).isNull();
        assertThat(card.getApplicationSource()).isNull();
        assertThat(card.getReceivedLinks()).isEmpty();
        assertThat(card.getPostalDelivery()).isNull();
        qso.setSpec(new Qso.Spec("instance", "new-activity", null, null, null, null, null));
        design.setImage(new CardImage("image-b", "/upload/b.png"));
        assertThat(card.getSpec().qsoSnapshots().getFirst().fields().qsoDate()).isEqualTo(LocalDate.of(2026, 11, 10));
        assertThat(card.getImage().attachmentName()).isEqualTo("image-a");
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
        assertThat(JsonUtils.jsonToObject(JsonUtils.objectToJson(card), Card.class).getSpec()).isEqualTo(card.getSpec());
    }

    @Test
    void distinctEyeballVersionsSplitInOriginalOrderWithIndependentImagesAndTheSameFrozenTimePlan() {
        var source = source(Map.of("cardVersion", "B、A;B", "cardTime", "1400-1700", "cardRemarks", " 原留言 "));
        var a = design("design-a");
        var b = design("design-b");
        b.setImage(new CardImage("image-b", "/upload/b.png"));
        var result = V2CardConversion.convert(source, target(Map.of(
            "A", new V2CardConversion.Destination("card-a", a), "B", new V2CardConversion.Destination("card-b", b)), Map.of()));
        assertThat(result.cards()).extracting(V2CardConversion.Converted::cardVersion).containsExactly("B", "A");
        assertThat(result.cards()).extracting(value -> value.card().getMetadata().getName()).containsExactly("card-b", "card-a");
        assertThat(result.cards()).extracting(value -> value.card().getImage().attachmentName()).containsExactly("image-b", "image-a");
        assertThat(result.eyeballTime().time().originalTime()).isEqualTo("1400-1700");
        assertThat(result.cards()).allSatisfy(value -> {
            var card = value.card();
            assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.CREATION);
            assertThat(card.getProduction()).isNull();
            assertThat(card.getSpec().qsoSnapshots()).isEmpty();
            assertThat(card.getEyeball().exchangeId()).isNull();
            assertThat(card.getEyeball().fields().exchangeTime()).isEqualTo("06:00");
            assertThat(card.getEyeball().fields().message()).isEqualTo(" 原留言 ");
            assertThat(card.getHandover()).isNull();
        });
    }

    @ParameterizedTest
    @CsvSource({"false,false,false,false,CREATION,UNPACKED", "true,false,false,false,MADE,UNPACKED",
        "false,true,false,false,MADE,UNPACKED", "false,false,true,false,MADE,DISPATCHED",
        "false,false,false,true,MADE,RECEIVED"})
    void explicitLifecycleFactsRemainUsableWithoutInventingParcelOrActionDetails(
        boolean issued, boolean packed, boolean sent, boolean receipt, Card.Stage stage, CardQuery.Delivery delivery) {
        var source = source(Map.of("cardIssued", issued, "envelopePrinted", packed,
            "cardSent", sent, "receiptConfirmed", receipt));
        var card = V2CardConversion.convert(source, target()).cards().getFirst().card();
        assertThat(card.getSpec().stage()).isEqualTo(stage);
        assertThat(CardDelivery.current(card, null)).isEqualTo(delivery);
        assertThat(card.getSpec().released()).isFalse();
        assertThat(card.getSpec().deleted()).isFalse();
        if (sent || receipt) {
            assertThat(card.getPostalDelivery().dispatchedAt()).isNull();
            assertThat(card.getPostalDelivery().recalls()).isEmpty();
            assertThatThrownBy(() -> CardDelivery.requireInHand(card))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
        if (receipt) { assertThat(card.getPostalDelivery().receipt()).isEqualTo(new Card.PostalReceipt(null, null, null, null)); }
        if (packed && !sent && !receipt) {
            assertThat(card.getNote().text()).contains("已打包", "重新核对并打包");
        }
    }

    @Test
    void receivingTheOtherStationsCardOrAStaleDerivedStatusDoesNotConfirmOurShipment() {
        var source = source(Map.of("cardReceived", true, "receivedAt", "2026-11-12 12:00:00"));
        source.getData().put("status", Map.of("flowStatus", "已签收"));
        var card = V2CardConversion.convert(source, target()).cards().getFirst().card();
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.CREATION);
        assertThat(card.getPostalDelivery()).isNull();
        assertThat(card.getReceivedLinks()).isEmpty();
    }

    @Test
    void knownServerUtcTimeAndHistoricalMissingFieldsUseExistingTimeRules() {
        var utc = source(Map.of("businessRemarks", "换卡申请审核通过后手动创建。申请编号：request-a", "cardTime", "0005"));
        var result = V2CardConversion.convert(utc, target());
        assertThat(result.eyeballTime().time().basis()).isEqualTo(V2EyeballTime.Basis.SERVER_UTC);
        assertThat(result.cards().getFirst().card().getEyeball().fields().exchangeTime()).isEqualTo("00:05");
        var missing = source(Map.of());
        spec(missing).remove("cardDate"); spec(missing).remove("cardTime"); spec(missing).remove("callSign");
        missing.getData().put("metadata", Map.of("name", SOURCE_ID));
        var card = V2CardConversion.convert(missing, target()).cards().getFirst().card();
        assertThat(card.getSpec().createdAt()).isNull();
        assertThat(card.getEyeball().fields().call()).isNull();
        assertThat(card.getEyeball().fields().exchangeDate()).isNull();
        assertThat(card.getEyeball().fields().exchangeTime()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"不发卡", ""})
    void nonPhysicalChoicesReturnOnlyTheirSuppressionForReconciliation(String version) {
        var source = source(Map.of("cardType", "QSO", "sceneType", "QSO", "qsoRecordName", "old-qso",
            "cardVersion", version, "businessRemarks", "不创建卡片"));
        spec(source).remove("cardDate"); spec(source).remove("cardTime");
        var result = V2CardConversion.convert(source, target());
        assertThat(result.cards()).isEmpty();
        assertThat(result.suppression().sourceQsoId()).isEqualTo("old-qso");
        assertThat(result.eyeballTime()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"cardType,SWL,UNSUPPORTED_CARD_SCENE", "sceneType,UNKNOWN,UNSUPPORTED_CARD_SCENE",
        "cardTime,1400-2400,INVALID_TIME", "cardDate,2026-02-30,INVALID_DATE",
        "qsoRecordName,private-ref,EYEBALL_QSO_RELATION_REQUIRES_REVIEW",
        "offlineActivityName,private-ref,ACTIVITY_REFERENCE_UNRESOLVED"})
    void inconsistentOrMalformedSourcesAreReportedWithoutLeakingValues(String field, String value, String code) {
        var source = source(Map.of(field, value));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target()))
            .isInstanceOfSatisfying(V2CardConversion.InvalidConversion.class, error -> assertThat(error.code()).isEqualTo(code))
            .hasMessageNotContaining("private-ref");
    }

    @ParameterizedTest
    @ValueSource(strings = {"cardIssued", "cardSent"})
    void absentLifecycleFactsDoNotBecomeNewUnsentCards(String field) {
        var source = source(Map.of());
        spec(source).remove(field);
        assertThatThrownBy(() -> V2CardConversion.convert(source, target()))
            .hasMessageContaining(field.equals("cardIssued") ? "PRODUCTION_STATE_REQUIRED" : "DISPATCH_STATE_REQUIRED");
        spec(source).put(field, "false");
        assertThatThrownBy(() -> V2CardConversion.convert(source, target())).hasMessageContaining("INVALID_FIELD_TYPE");
    }

    @Test
    void historicalActionTimeDeclarationsStayVerbatimWithoutBecomingActualEventTimes() {
        var source = source(Map.of("cardIssued", true, "cardSent", true, "receiptConfirmed", true,
            "cardIssuedAt", " 2026/11/12 12:00:00 ", "sentAt", "原寄出时间文字，尚无法解析",
            "receivedAt", "2026-11-13 01:02:03"));
        JsonNode before = JSON.valueToTree(source.getData());
        var card = V2CardConversion.convert(source, target()).cards().getFirst().card();
        assertThat(card.getProduction()).isEqualTo(new Card.Production(null, null, null));
        assertThat(card.getPostalDelivery().dispatchedAt()).isNull();
        assertThat(card.getPostalDelivery().receipt()).isEqualTo(new Card.PostalReceipt(null, null, null, null));
        assertThat(CardDelivery.current(card, null)).isEqualTo(CardQuery.Delivery.RECEIVED);
        assertThat(card.getNote().text()).isEqualTo("原制卡时间文字： 2026/11/12 12:00:00 "
            + "\n原寄出时间文字：原寄出时间文字，尚无法解析\n原收到对方卡时间文字：2026-11-13 01:02:03");
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"true,false,false,UNKNOWN,MADE", "true,true,true,UNKNOWN,MADE",
        "false,false,false,NOT_HANDED_OVER,CREATION"})
    void offlineCardsKeepUnknownHandoverForMadeCardsAndPendingHandoverForUnmadeCards(
        boolean issued, boolean sent, boolean receipt, Card.HandoverStatus handover, Card.Stage stage) {
        var source = source(Map.of("sceneType", "EYEBALL", "cardIssued", issued, "cardSent", sent,
            "receiptConfirmed", receipt, "offlineActivityName", "old-activity"));
        var usual = target();
        var target = new V2CardConversion.Target(usual.sourceCardId(), usual.callsignId(), usual.stationCallsign(),
            usual.browserTimeZone(), usual.cardsByVersion(), usual.qsos(), Map.of("old-activity", " 原活动名称 "));
        var card = V2CardConversion.convert(source, target).cards().getFirst().card();
        assertThat(card.type()).isEqualTo(Card.Type.EYEBALL_OFFLINE);
        assertThat(card.getSpec().stage()).isEqualTo(stage);
        assertThat(card.getHandover()).isEqualTo(new Card.Handover(handover, null, null, null, null));
        assertThat(card.getPostalDelivery()).isNull();
        assertThat(card.getEyeball().occasion()).isEqualTo(" 原活动名称 ");
        assertThat(card.getEyeball().exchangeId()).isNull();
        assertThat(card.handoverLocksContent()).isEqualTo(issued);
        assertThat(CardDelivery.current(card, null)).isEqualTo(issued
            ? CardQuery.Delivery.OFFLINE_UNKNOWN : CardQuery.Delivery.OFFLINE_PENDING);
        if (sent) { assertThat(card.getNote().text()).contains("原线下卡片已标记发卡。"); }
        if (receipt) { assertThat(card.getNote().text()).contains("原线下卡片已标记签收。"); }
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void onlyDefinitelyUnmadeBlankActivityCardsAreIgnoredWithAnExplicitPreviewReason(String call) {
        var source = source(Map.of("sceneType", "EYEBALL", "offlineActivityName", "old-activity"));
        spec(source).put("callSign", call);
        JsonNode before = JSON.valueToTree(source.getData());
        var result = V2CardConversion.convert(source, targetWithActivity());
        assertThat(result.cards()).isEmpty();
        assertThat(result.suppression()).isNull();
        assertThat(result.eyeballTime()).isNull();
        assertThat(result.selection().disposition()).isEqualTo(V2CardSelection.Disposition.IGNORED);
        assertThat(result.selection().ignoreReason()).isEqualTo(V2CardSelection.IgnoreReason.UNMADE_OFFLINE_ACTIVITY_WITHOUT_CALLSIGN);
        assertThat(V2CardSelection.inspect(source, targetWithActivity().activityNames())).isEqualTo(result.selection());
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cardIssued", "envelopePrinted", "cardSent", "receiptConfirmed"})
    void anyProductionOrLaterPositiveEvidencePreservesBlankActivityCardsAndTheirConsumption(String field) {
        var source = source(Map.of("sceneType", "EYEBALL", "offlineActivityName", "old-activity", "callSign", "", field, true));
        // Positive evidence remains authoritative even when another lifecycle field is absent.
        spec(source).remove(field.equals("cardIssued") ? "envelopePrinted" : "cardIssued");
        var result = V2CardConversion.convert(source, targetWithActivity());
        assertThat(result.selection().disposition()).isEqualTo(V2CardSelection.Disposition.PHYSICAL);
        assertThat(result.selection().ignoreReason()).isNull();
        assertThat(result.cards()).hasSize(1);
        var card = result.cards().getFirst().card();
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.MADE);
        assertThat(card.getSpec().released()).isFalse();
        assertThat(card.getSpec().deleted()).isFalse();
        assertThat(card.getEyeball().fields().call()).isNull();
        assertThat(card.getEyeball().exchangeId()).isNull();
        assertThat(card.getHandover()).isEqualTo(new Card.Handover(Card.HandoverStatus.UNKNOWN, null, null, null, null));
        assertThat(card.getPostalDelivery()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cardIssued", "envelopePrinted", "cardSent", "receiptConfirmed"})
    void missingLifecycleEvidenceCannotBeUsedToIgnoreABlankActivityCard(String field) {
        var source = source(Map.of("sceneType", "EYEBALL", "offlineActivityName", "old-activity", "callSign", ""));
        spec(source).remove(field);
        assertThatThrownBy(() -> V2CardSelection.inspect(source, targetWithActivity().activityNames()))
            .isInstanceOfSatisfying(V2CardSelection.InvalidSelection.class,
                error -> assertThat(error.code()).isEqualTo("OFFLINE_ACTIVITY_CARD_STATE_REQUIRED"));
        assertThatThrownBy(() -> V2CardConversion.convert(source, targetWithActivity()))
            .hasMessageContaining("OFFLINE_ACTIVITY_CARD_STATE_REQUIRED");
    }

    @Test
    void blankOfflineCardsWithoutAnActivityAreRetainedAndUnresolvedActivityReferencesAreNotIgnored() {
        var source = source(Map.of("sceneType", "EYEBALL", "callSign", ""));
        var result = V2CardConversion.convert(source, target());
        assertThat(result.selection().disposition()).isEqualTo(V2CardSelection.Disposition.PHYSICAL);
        var card = result.cards().getFirst().card();
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.CREATION);
        assertThat(card.getEyeball().fields().call()).isNull();
        assertThat(card.getEyeball().occasion()).isNull();
        assertThat(card.getHandover().status()).isEqualTo(Card.HandoverStatus.NOT_HANDED_OVER);
        spec(source).put("offlineActivityName", "unresolved");
        assertThatThrownBy(() -> V2CardConversion.convert(source, target())).hasMessageContaining("ACTIVITY_REFERENCE_UNRESOLVED");
    }

    @Test
    void qslRequiresOneResolvedQsoAndOneDesignInTheSameInstance() {
        var source = source(Map.of("cardType", "QSO", "sceneType", "QSO", "qsoRecordName", "old-qso"));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target())).hasMessageContaining("TARGET_QSO_MISMATCH");
        var qso = qso();
        var spec = qso.getSpec();
        qso.setSpec(new Qso.Spec("other-instance", spec.activityId(), spec.fields(), null, null, null, null));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target(Map.of(
            "A", new V2CardConversion.Destination("card-a", design("design-a"))), Map.of("old-qso", qso))))
            .hasMessageContaining("TARGET_QSO_MISMATCH");
        spec(source).put("cardVersion", "A、B");
        assertThatThrownBy(() -> V2CardConversion.convert(source, target()))
            .hasMessageContaining("MULTIPLE_QSL_DESIGNS_REQUIRE_REVIEW");
    }

    @Test
    void resolvedDestinationsCannotCollapseTwoPhysicalVersionsOrCrossInstances() {
        var source = source(Map.of("cardVersion", "A、B"));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target())).hasMessageContaining("CARD_DESTINATIONS_MISMATCH");
        var first = new V2CardConversion.Destination("card-a", design("design-a"));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target(Map.of("A", first, "B", first), Map.of())))
            .hasMessageContaining("TARGET_CARD_DESIGN_MISMATCH");
        var foreign = design("design-b");
        var spec = foreign.getSpec();
        foreign.setSpec(new CardDesign.Spec("other-instance", spec.name(), spec.usages(), spec.designVersion(),
            true, false, 1L, 10, null, null, null, null));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target(Map.of("A", first,
            "B", new V2CardConversion.Destination("card-b", foreign)), Map.of())))
            .hasMessageContaining("TARGET_CARD_DESIGN_MISMATCH");
    }

    @Test
    void businessTextIsKeptVerbatimAndOverlongCombinedNotesAreRejected() {
        var source = source(Map.of("businessRemarks", " 业务原文\n第二行 ", "sentRemarks", " 原寄送说明 "));
        var card = V2CardConversion.convert(source, target()).cards().getFirst().card();
        assertThat(card.getNote().text()).isEqualTo("业务备注： 业务原文\n第二行 \n发信说明： 原寄送说明 ");
        spec(source).put("businessRemarks", "字".repeat(2000));
        assertThatThrownBy(() -> V2CardConversion.convert(source, target())).hasMessageContaining("FIELD_TOO_LONG");
    }

    private static V2CardConversion.Target target() {
        return target(Map.of("A", new V2CardConversion.Destination("card-a", design("design-a"))), Map.of());
    }

    private static V2CardConversion.Target targetWithActivity() {
        var usual = target();
        return new V2CardConversion.Target(usual.sourceCardId(), usual.callsignId(), usual.stationCallsign(),
            usual.browserTimeZone(), usual.cardsByVersion(), usual.qsos(), Map.of("old-activity", "原活动名称"));
    }

    private static V2CardConversion.Target target(Map<String, V2CardConversion.Destination> destinations, Map<String, Qso> qsos) {
        return new V2CardConversion.Target(SOURCE_ID, "instance", "BG0OWN/P", "Asia/Shanghai", destinations, qsos, Map.of());
    }

    private static CardDesign design(String id) {
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(id));
        design.setSpec(new CardDesign.Spec("instance", "卡款", new CardDesign.Usages(false, false, false),
            "1", false, true, 1L, 10, null, null, null, null));
        design.setImage(new CardImage("image-a", "/upload/a.png"));
        return design;
    }

    private static Qso qso() {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata("qso-target"));
        qso.setActivityName("当前活动");
        qso.setSpec(new Qso.Spec("instance", "activity-target",
            new QsoFields(LocalDate.of(2026, 11, 10), "06:30", "BG0OWN/P", "BG0TST/P", "SSB", "20M",
                null, "我方位置", null, "对方位置", null, null, null, null, null, null, null, null, null, null, null),
            null, null, null, null));
        return qso;
    }

    private static Unstructured source(Map<String, Object> overrides) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("cardType", "EYEBALL"); fields.put("sceneType", "ONLINE_EYEBALL");
        fields.put("cardVersion", "A"); fields.put("callSign", "BG0TST/P");
        fields.put("cardDate", "2026-11-12"); fields.put("cardTime", "0005");
        fields.put("cardIssued", false); fields.put("envelopePrinted", false);
        fields.put("cardSent", false); fields.put("receiptConfirmed", false); fields.put("cardReceived", false);
        fields.putAll(overrides);
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "CardRecord"); data.put("metadata", Map.of("name", SOURCE_ID, "creationTimestamp", CREATED.toString()));
        data.put("spec", fields);
        return new Unstructured(data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(Unstructured source) { return (Map<String, Object>) source.getData().get("spec"); }
}
