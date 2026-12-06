package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Extension;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

/** Synthetic object graphs only: these quantities and attachment references are not real stock/file evidence. */
@SuppressWarnings({"removal", "deprecation"})
class V2MigrationTargetsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RECEIVED = "R0002-20260102";
    private static final Instant CONFIRMED = Instant.parse("2026-11-13T01:00:00Z");
    private static final Instant ACCOUNT_CREATED = Instant.parse("2020-01-01T00:00:00Z");
    private static final CardDesign.Usages USAGES = new CardDesign.Usages(true, true, true);
    private static final CardImage IMAGE_A = new CardImage("image-a", "/upload/a.png");
    private static final CardImage IMAGE_B = new CardImage("image-b", "/upload/b.png");

    @Test
    void selectedSplitCandidatesKeepOneReceiptWithDistinctCurrentEdges() {
        var sources = splitSources();
        var preview = V2MigrationPreview.plan(sources, "UTC", "UTC");
        var ids = preview.receivedLinks().getFirst().candidates().stream()
            .map(value -> value.previewKey()).toList();
        var plan = assemble(sources, choices(true, null,
            Map.of(RECEIVED, V2ReceivedLinkPlanning.Choice.multiple(ids))), true);
        var receipt = one(plan, ReceivedItem.class);
        var cards = all(plan, Card.class);
        assertThat(cards).hasSize(2).allSatisfy(card ->
            assertThat(card.currentReceivedIds()).containsExactly(receipt.getMetadata().getName()));
        assertThat(cards.stream().flatMap(card -> card.getReceivedLinks().stream())
            .map(Card.ReceivedLink::requestId)).doesNotHaveDuplicates();
        assertThatThrownBy(() -> assemble(sources, choices(true, null,
            Map.of(RECEIVED, V2ReceivedLinkPlanning.Choice.multiple(List.of(ids.getFirst(), ids.getFirst())))), true))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("重复");
    }

    @Test
    void assemblesOneOwnedGraphWithTheOriginalRelationAndPreservedNumberFloor() {
        var plan = assemble(sources(), choices(false, null, Map.of()), false);
        var instance = one(plan, CallsignInstance.class);
        var activity = one(plan, Activity.class);
        var design = one(plan, CardDesign.class);
        var order = one(plan, CardDesignOrder.class);
        var qso = one(plan, Qso.class);
        var card = one(plan, Card.class);
        var received = one(plan, ReceivedItem.class);

        assertThat(plan.records()).hasSize(7);
        assertThat(plan.callsignId()).isEqualTo(instance.getMetadata().getName());
        assertThat(instance.getSpec().callsign()).isEqualTo("BI1OWN");
        assertThat(instance.getSpec().ownerUsername()).isEqualTo("synthetic-admin");
        assertThat(instance.getSpec().ownerAccountCreatedAt()).isEqualTo(ACCOUNT_CREATED);
        assertThat(instance.getSpec().createdAt()).isEqualTo(CONFIRMED);
        assertThat(instance.getSpec().defaultActivityId()).isEqualTo(activity.getMetadata().getName());
        assertThat(instance.getReceivedSequenceFloor()).isEqualTo(17L);
        assertThat(activity.getSpec().callsignId()).isEqualTo(plan.callsignId());
        assertThat(design.getSpec().callsignId()).isEqualTo(plan.callsignId());
        assertThat(order.getSpec().callsignId()).isEqualTo(plan.callsignId());
        assertThat(order.getSpec().designIds()).containsExactly(design.getMetadata().getName());
        assertThat(qso.getSpec().callsignId()).isEqualTo(plan.callsignId());
        assertThat(qso.getSpec().activityId()).isEqualTo(activity.getMetadata().getName());
        assertThat(qso.getSpec().fields().stationCallsign()).isEqualTo("BI1OWN/P");
        assertThat(card.getSpec().callsignId()).isEqualTo(plan.callsignId());
        assertThat(card.getSpec().cardDesignId()).isEqualTo(design.getMetadata().getName());
        assertThat(card.getSpec().qsoSnapshots()).hasSize(1);
        assertThat(card.getSpec().qsoSnapshots().getFirst().qsoId()).isEqualTo(qso.getMetadata().getName());
        assertThat(card.getSpec().qsoSnapshots().getFirst().fields()).isEqualTo(qso.getSpec().fields());
        assertThat(card.getImage()).isEqualTo(IMAGE_A);
        assertThat(received.getSpec().callsignId()).isEqualTo(plan.callsignId());
        assertThat(received.getSpec().sequence()).isEqualTo(2L);
        assertThat(card.getReceivedLinks()).hasSize(1);
        var link = card.getReceivedLinks().getFirst();
        assertThat(link.receivedItemId()).isEqualTo(received.getMetadata().getName());
        assertThat(link.receivedNumber()).isEqualTo("R-000002");
        assertThat(link.actor()).isEqualTo("synthetic-admin");
        assertThat(link.at()).isEqualTo(CONFIRMED);
        assertThat(link.cardVersion()).isNull();
        assertThat(link.receivedVersion()).isNull();
        assertThat(link.unlink()).isNull();
    }

    @Test
    void sourceIsUnchangedAndReassemblyHasStableIdentitiesAndIndependentSnapshots() throws Exception {
        var sources = sources();
        JsonNode original = JSON.valueToTree(sources.stream().map(Unstructured::getData).toList());
        var choices = choices(false, null, Map.of());
        var first = assemble(sources, choices, false);
        var second = assemble(sources, choices, false);
        var before = JsonUtils.mapper().readTree(JsonUtils.objectToJson(first.records()));
        assertThat(JsonUtils.mapper().readTree(JsonUtils.objectToJson(second.records()))).isEqualTo(before);
        assertThat(first.records()).extracting(value -> value.getMetadata().getName()).doesNotHaveDuplicates();

        var qso = one(first, Qso.class);
        var previous = qso.getSpec();
        qso.setSpec(new Qso.Spec(previous.callsignId(), previous.activityId(), null,
            previous.createdBy(), previous.createdAt(), previous.updatedBy(), previous.updatedAt()));
        one(first, CardDesign.class).setImage(IMAGE_B);
        var card = one(first, Card.class);
        assertThat(card.getSpec().qsoSnapshots().getFirst().fields().qsoDate()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(card.getImage()).isEqualTo(IMAGE_A);
        assertThat(JsonUtils.mapper().readTree(JsonUtils.objectToJson(second.records()))).isEqualTo(before);
        assertThat(JSON.<JsonNode>valueToTree(sources.stream().map(Unstructured::getData).toList())).isEqualTo(original);
    }

    @Test
    void insufficientKnownBaseIsRaisedToConsumptionWhileExplicitCountTakesPrecedence() {
        var sources = sources();
        spec(find(sources, "design-a")).put("availableInventory", 0);
        var raised = assemble(sources, choices(false, null, Map.of()), false);
        assertThat(one(raised, CardDesign.class).getSpec().totalQuantity()).isEqualTo(1);
        assertThat(all(raised, Card.class)).hasSize(1);

        // Explicit synthetic test input: one occupied card plus three counted blanks.
        var counted = assemble(sources, choices(false, 3L, Map.of()), false);
        assertThat(one(counted, CardDesign.class).getSpec().totalQuantity()).isEqualTo(4);
        assertThat(all(counted, Card.class)).hasSize(1);
        assertThat(spec(find(sources, "design-a")).get("availableInventory")).isEqualTo(0);
    }

    @Test
    void splitCardsRequireAReviewedReceiptChoiceAndExplicitNoLinkKeepsOnePhysicalReceipt() {
        var sources = splitSources();
        assertThatThrownBy(() -> assemble(sources, choices(true, null, Map.of()), true))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("关联尚未核对完成");
        var plan = assemble(sources, choices(true, null, Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice(null))), true);
        assertThat(all(plan, Card.class)).hasSize(2).allSatisfy(card -> assertThat(card.getReceivedLinks()).isEmpty());
        assertThat(all(plan, ReceivedItem.class)).hasSize(1);
    }

    @Test
    void aSelectedSplitCandidateLinksOnlyThatSpecificCard() {
        var sources = splitSources();
        var preview = V2MigrationPreview.plan(sources, "UTC", "UTC");
        var selected = preview.receivedLinks().getFirst().candidates().stream()
            .filter(value -> value.cardVersion().equals("B")).findFirst().orElseThrow();
        var plan = assemble(sources, choices(true, null,
            Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice(selected.previewKey()))), true);
        var cards = all(plan, Card.class);
        assertThat(cards).hasSize(2);
        var linked = cards.stream().filter(card -> !card.getReceivedLinks().isEmpty()).toList();
        assertThat(linked).hasSize(1);
        assertThat(linked.getFirst().getSpec().designName()).isEqualTo("B");
        assertThat(linked.getFirst().getImage()).isEqualTo(IMAGE_B);
        assertThat(linked.getFirst().getReceivedLinks().getFirst().receivedItemId())
            .isEqualTo(one(plan, ReceivedItem.class).getMetadata().getName());
    }

    @Test
    void anExistingCardOutsideTheOriginalReceiptRelationCannotBeSelected() {
        var sources = splitSources();
        sources.add(eyeballCard("unrelated-card", "A"));
        var preview = V2MigrationPreview.plan(sources, "UTC", "UTC");
        var unrelated = preview.physicalCards().stream()
            .filter(value -> value.sourceCardId().equals("unrelated-card")).findFirst().orElseThrow();
        assertThatThrownBy(() -> assemble(sources, choices(true, null,
            Map.of(RECEIVED, new V2ReceivedLinkPlanning.Choice(unrelated.previewKey()))), true))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("原关联候选");
    }

    @Test
    void unknownReceiptAndIncompleteDesignReviewsCannotCreateTargets() {
        var sources = sources();
        assertThatThrownBy(() -> assemble(sources, choices(false, null,
            Map.of("not-in-source", new V2ReceivedLinkPlanning.Choice(null))), false))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("来物不在本次迁移范围");
        var complete = choices(false, null, Map.of());
        var missingDesign = new V2MigrationTargets.Choices(complete.planId(), complete.callsign(), complete.owner(),
            complete.ownerAccountCreatedAt(), complete.confirmedAt(), complete.confirmedQsoStationCallsign(), Map.of(), Map.of(), true);
        assertThatThrownBy(() -> assemble(sources, missingDesign, false))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("卡款核对项与当前来源不一致");
    }

    @Test
    void currentImagesMustBelongToTheirSourceDesign() {
        assertThatThrownBy(() -> V2MigrationTargets.assemble(sources(), "UTC", "UTC", choices(false, null, Map.of()),
            Map.of("design-a", IMAGE_B)))
            .isInstanceOfSatisfying(V2CardDesignConversion.InvalidConversion.class,
                error -> assertThat(error.code()).isEqualTo("IMAGE_REFERENCE_MISMATCH"));
    }

    @Test
    void whitespaceInTheSourceDesignNameDoesNotBreakItsCardRelationOrRewriteItsText() {
        var sources = sources();
        spec(find(sources, "design-a")).put("cardVersion", " A ");
        var plan = assemble(sources, choices(false, null, Map.of()), false);
        var design = one(plan, CardDesign.class);
        assertThat(design.getSpec().name()).isEqualTo(" A ");
        assertThat(one(plan, Card.class).getSpec().cardDesignId()).isEqualTo(design.getMetadata().getName());
        assertThat(spec(find(sources, "design-a")).get("cardVersion")).isEqualTo(" A ");
    }

    @Test
    void twoPhysicalCardsForTheSameQsoAreRejected() {
        var sources = sources();
        sources.add(source("CardRecord", "second-qsl-card", spec(find(sources, "card-old"))));
        assertThatThrownBy(() -> assemble(sources, choices(false, null, Map.of()), false))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("同一QSO对应多张有效卡");
    }

    @Test
    void aQslCardCannotPointToAMissingSourceQso() {
        var sources = sources();
        spec(find(sources, "card-old")).put("qsoRecordName", "unrelated-qso");
        assertThatThrownBy(() -> assemble(sources, choices(false, null, Map.of()), false))
            .isInstanceOfSatisfying(V2CardConversion.InvalidConversion.class,
                error -> assertThat(error.code()).isEqualTo("TARGET_QSO_MISMATCH"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentOrAmbiguousStationSourceCannotChooseAnOwnerImplicitly(boolean duplicate) {
        var sources = sources();
        if (duplicate) { sources.add(source("StationProfile", "other-station", Map.of("myCallSign", "BI1OTHER"))); }
        else { sources.removeIf(value -> value.getKind().equals("StationProfile")); }
        assertThatThrownBy(() -> assemble(sources, choices(false, null, Map.of()), false))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("唯一旧台站资料");
    }

    private static V2MigrationTargets.Plan assemble(List<Unstructured> sources, V2MigrationTargets.Choices choices,
                                                     boolean split) {
        return V2MigrationTargets.assemble(sources, "UTC", "UTC", choices,
            split ? Map.of("design-a", IMAGE_A, "design-b", IMAGE_B) : Map.of("design-a", IMAGE_A));
    }

    private static V2MigrationTargets.Choices choices(boolean split, Long countedBlanks,
                                                       Map<String, V2ReceivedLinkPlanning.Choice> links) {
        var designs = new LinkedHashMap<String, V2MigrationTargets.DesignChoice>();
        designs.put("design-a", new V2MigrationTargets.DesignChoice(USAGES, countedBlanks, 1));
        if (split) { designs.put("design-b", new V2MigrationTargets.DesignChoice(USAGES, null, 2)); }
        return new V2MigrationTargets.Choices("synthetic-plan", "bi1own", "synthetic-admin", ACCOUNT_CREATED,
            CONFIRMED, "BI1OWN/P", designs, links, true);
    }

    private static List<Unstructured> sources() {
        return new ArrayList<>(List.of(
            source("StationProfile", "station-old", Map.of("myCallSign", "BI1OWN", "myName", "合成收件人",
                "myAddress", "合成地址", "myNameEn", "Synthetic Recipient", "myAddressEn", "Synthetic Address")),
            design("design-a", "A", "image-a"),
            source("QsoRecord", "qso-old", Map.of("sceneType", "QSO", "date", "2026-01-01", "time", "1234",
                "timezone", "UTC", "callSign", "BG1TST", "myRigMode", "SSB", "freq", "14.250")),
            source("CardRecord", "card-old", Map.of("cardType", "QSO", "sceneType", "QSO", "cardVersion", "A",
                "qsoRecordName", "qso-old", "callSign", "BG1TST", "cardIssued", true, "cardSent", false,
                "envelopePrinted", false, "receiptConfirmed", false)),
            source("ReceiveRecord", RECEIVED, Map.of("cardType", "QSO", "businessType", "QSO", "callSign", "BG1TST",
                "receivedDate", "2026-01-02", "outboundCardNames", "card-old")),
            source("SystemSetting", "setting-old", Map.of("receiveRecordSequence", 17))));
    }

    private static List<Unstructured> splitSources() {
        var sources = sources();
        sources.removeIf(value -> value.getMetadata().getName().equals("card-old"));
        sources.add(eyeballCard("card-old", "A、B"));
        sources.add(design("design-b", "B", "image-b"));
        spec(find(sources, RECEIVED)).put("cardType", "EYEBALL");
        spec(find(sources, RECEIVED)).put("businessType", "ONLINE_EYEBALL");
        return sources;
    }

    private static Unstructured design(String name, String version, String image) {
        return source("StationCard", name, Map.of("cardVersion", version, "availableInventory", 5,
            "imageAttachmentName", image, "sortOrder", 1));
    }

    private static Unstructured eyeballCard(String name, String version) {
        return source("CardRecord", name, Map.of("cardType", "EYEBALL", "sceneType", "ONLINE_EYEBALL",
            "cardVersion", version, "callSign", "BG1TST", "cardDate", "2026-01-01", "cardTime", "1234",
            "cardIssued", true, "cardSent", false, "envelopePrinted", false, "receiptConfirmed", false));
    }

    private static Unstructured source(String kind, String name, Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", Map.of("name", name, "creationTimestamp", "2026-01-01T01:00:00Z"));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }

    private static Unstructured find(List<Unstructured> sources, String name) {
        return sources.stream().filter(value -> value.getMetadata().getName().equals(name)).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(Unstructured value) {
        return (Map<String, Object>) value.getData().get("spec");
    }

    private static <T extends Extension> List<T> all(V2MigrationTargets.Plan plan, Class<T> type) {
        return plan.records().stream().filter(type::isInstance).map(type::cast).toList();
    }

    private static <T extends Extension> T one(V2MigrationTargets.Plan plan, Class<T> type) {
        var values = all(plan, type);
        assertThat(values).hasSize(1);
        return values.getFirst();
    }
}
