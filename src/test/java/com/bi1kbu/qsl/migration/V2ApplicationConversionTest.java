package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.migration.V2ApplicationConversion.CardKey;
import com.bi1kbu.qsl.migration.V2ApplicationDisposition.CardBinding;
import com.bi1kbu.qsl.migration.V2ApplicationDisposition.Entry;
import com.bi1kbu.qsl.migration.V2ApplicationDisposition.UncreatedItem;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2ApplicationConversionTest {
    private static final String SCOPE = "instance";
    private static final Instant SUBMITTED = Instant.parse("2026-10-01T04:00:00Z");
    private static final CardApplication.Delivery DELIVERY = new CardApplication.Delivery(CardApplication.Route.DIRECT,
        new CardApplication.Contact("测试收件人", null, "测试地址", null, null, null), null, null);

    @Test
    void historicalDeclarationCompletesWithoutCreatingPlansCardsPublicAccessOrNotifications() {
        var source = exchange("已通过", false, "历史已创建卡片", "A，B");
        var before = JsonUtils.objectToJson(source.getData());
        var plan = V2ApplicationDisposition.plan(V2ApplicationInspection.inspect(List.of(source))).entries().getFirst();

        var result = V2ApplicationConversion.convert(source, plan, targets(Map.of()), DELIVERY);
        var value = result.application();

        assertThat(value.getState()).isEqualTo(CardApplication.State.COMPLETED);
        assertThat(value.getSpec().selections()).hasSize(2);
        assertThat(value.getAllocations()).isEmpty();
        assertThat(value.getItemResults()).isEmpty();
        assertThat(value.currentRequestKeys()).isEmpty();
        assertThat(value.reservedDesignIds()).isEmpty();
        assertThat(result.cardLinks()).isEmpty();
        assertThat(value.getFulfilment()).isNull();
        assertThat(value.getProgressToken()).isNull();
        assertThat(value.getNotificationSubscription()).isNull();
        assertThat(value.getNotifications()).isEmpty();
        assertThat(value.getPendingAudit()).isNull();
        assertThat(value.getSpec().email()).isEqualTo("synthetic@example.invalid");
        assertThat(JsonUtils.objectToJson(source.getData())).isEqualTo(before);
    }

    @Test
    void existingMultiDesignCardGetsTwoConcreteStableLinksWithoutMutatingTheCards() {
        var source = exchange("已通过", true, "old-card", "A，B");
        map(source, "status").put("cardCreatedBy", "历史标记人不一定是建卡人");
        map(source, "status").put("cardCreatedAt", "2026-10-05 12:00:00");
        var a = card("card-a", "A", null);
        var b = card("card-b", "B", null);
        var targets = targets(Map.of(new CardKey("old-card", "A"), a, new CardKey("old-card", "B"), b));
        var plan = entry(source, CardApplication.State.COMPLETED, List.of(
            new CardBinding("old-card", null, "A"), new CardBinding("old-card", null, "B")), List.of());
        var before = JsonUtils.objectToJson(List.of(a, b));

        var first = V2ApplicationConversion.convert(source, plan, targets, DELIVERY);
        var second = V2ApplicationConversion.convert(source, plan, targets, DELIVERY);

        assertThat(first.application().getAllocations()).hasSize(2);
        assertThat(first.application().getItemResults()).extracting(value -> value.cardId())
            .containsExactly("card-a", "card-b");
        assertThat(first.cardLinks()).isEqualTo(second.cardLinks());
        for (int i = 0; i < 2; i++) {
            var allocation = first.application().getAllocations().get(i);
            assertThat(first.cardLinks().get(i).source().commandId())
                .isEqualTo(allocation.commandId(first.application().getMetadata().getName()));
        }
        assertThat(first.application().getItemResults()).allSatisfy(result -> {
            assertThat(result.actor()).isNull();
            assertThat(result.at()).isNull();
        });
        assertThat(JsonUtils.objectToJson(List.of(a, b))).isEqualTo(before);
    }

    @Test
    void preservesRealSubmissionInstantAndConvertsOnlyServerLocalReviewTime() {
        var source = exchange("已通过", false, "历史已创建卡片", "A");
        var value = V2ApplicationConversion.convert(source,
            entry(source, CardApplication.State.COMPLETED, List.of(), List.of()), targets(Map.of()), DELIVERY).application();

        assertThat(value.getSpec().submittedAt()).isEqualTo(SUBMITTED);
        assertThat(value.currentDecision().at()).isEqualTo(Instant.parse("2026-10-02T04:00:00Z"));
        assertThat(value.currentDecision().actor()).isEqualTo("旧审核人");
        assertThat(value.getMetadata().getCreationTimestamp()).isNull();
    }

    @Test
    void rejectedHistoryRetainsDecisionAndSelectionsButNeverReserves() {
        var source = exchange("已拒绝", false, "", "A");
        var plan = V2ApplicationDisposition.plan(V2ApplicationInspection.inspect(List.of(source))).entries().getFirst();
        var value = V2ApplicationConversion.convert(source, plan, targets(Map.of()), DELIVERY).application();

        assertThat(value.getState()).isEqualTo(CardApplication.State.REJECTED);
        assertThat(value.currentDecision().reason()).isEqualTo("历史审核说明");
        assertThat(value.getSpec().selections()).hasSize(1);
        assertThat(value.getAllocations()).isEmpty();
        assertThat(value.currentRequestKeys()).isEmpty();
        assertThat(value.getNotifications()).isEmpty();
    }

    @Test
    void uncreatedEyeballContinuesAsApprovedWithOneReservationPerDesignAndNoRunner() {
        var source = exchange("已通过", false, "", "A，B");
        var plan = V2ApplicationDisposition.plan(V2ApplicationInspection.inspect(List.of(source))).entries().getFirst();
        var value = V2ApplicationConversion.convert(source, plan, targets(Map.of()), DELIVERY).application();

        assertThat(value.getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(value.getAllocations()).extracting(item -> item.cardDesignId()).containsExactly("design-A", "design-B");
        assertThat(value.reservedDesignIds()).containsExactlyInAnyOrder("design-A", "design-B");
        assertThat(value.getFulfilment()).isNull();
        assertThat(value.getItemResults()).isEmpty();
    }

    @Test
    void qslPreservesExistingCardAndFreezesCurrentQsosWithOneReservationPerUncreatedQso() {
        var source = qsl();
        var existing = card("card-q1", "A", qso("Q1"));
        var plan = entry(source, CardApplication.State.APPROVED,
            List.of(new CardBinding("old-q1", "Q1", "A")),
            List.of(new UncreatedItem("Q2", "A"), new UncreatedItem("Q3", "A")));

        var value = V2ApplicationConversion.convert(source, plan,
            targets(Map.of(new CardKey("old-q1", "A"), existing)), DELIVERY).application();

        assertThat(value.getAllocations()).hasSize(3);
        assertThat(value.getAllocations().getFirst().qsos()).extracting(item -> item.qsoId()).containsExactly("new-Q1");
        assertThat(value.getAllocations().get(1).qsos()).extracting(item -> item.qsoId()).containsExactly("new-Q2");
        assertThat(value.getAllocations().getLast().qsos()).extracting(item -> item.qsoId()).containsExactly("new-Q3");
        assertThat(value.getSpec().selections()).allSatisfy(selection -> {
            assertThat(selection.qsoRevision()).isEqualTo("revision-" + selection.qsoId().substring(4));
            assertThat(selection.qso().call()).isEqualTo("BG0TST/P");
            assertThat(selection.qso().qsoDate()).isEqualTo("2026-09-01");
        });
        assertThat(value.getItemResults()).hasSize(1);
        assertThat(value.getItemResults().getFirst().cardId()).isEqualTo("card-q1");
        assertThat(value.getItemResults().getFirst().at()).isNull();
        assertThat(value.getSpec().submittedAt()).isEqualTo(SUBMITTED);
    }

    @Test
    void missingHistoricalTimesStayUnknownButCannotScheduleAnEyeballWithoutItsRequiredTime() {
        var source = exchange("已通过", false, "历史已创建卡片", "A");
        map(source, "metadata").remove("creationTimestamp");
        map(source, "status").remove("reviewedAt");
        map(source, "status").remove("reviewedBy");
        var completed = entry(source, CardApplication.State.COMPLETED, List.of(), List.of());
        var value = V2ApplicationConversion.convert(source, completed, targets(Map.of()), DELIVERY).application();
        assertThat(value.getSpec().submittedAt()).isNull();
        assertThat(value.currentDecision().at()).isNull();
        assertThat(value.currentDecision().actor()).isNull();
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source,
            entry(source, CardApplication.State.APPROVED, List.of(), List.of(new UncreatedItem(null, "A"))),
            targets(Map.of()), DELIVERY)).hasMessageContaining("UNFINISHED_APPLICATION_TIME_REQUIRED");
    }

    @Test
    void unresolvedStateTimeAndDependenciesFailWithoutPartialTargetWrites() {
        var source = exchange("已通过", false, "", "A");
        var plan = entry(source, CardApplication.State.APPROVED, List.of(), List.of(new UncreatedItem(null, "A")));
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source,
            new Entry(plan.source(), plan.reviewState(), null, List.of(), List.of(), List.of()), targets(Map.of()), DELIVERY))
            .hasMessageContaining("UNRESOLVED_DISPOSITION");
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source, plan, targets(Map.of()), null))
            .hasMessageContaining("DELIVERY_UNRESOLVED");
        map(source, "status").put("reviewedAt", "2026-02-30 12:00:00");
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source, plan, targets(Map.of()), DELIVERY))
            .hasMessageContaining("INVALID_TIME");
    }

    @Test
    void targetCardFromAnotherInstanceOrAnExistingApplicationCannotBeRebound() {
        var source = exchange("已通过", true, "old-card", "A");
        var plan = entry(source, CardApplication.State.COMPLETED,
            List.of(new CardBinding("old-card", null, "A")), List.of());
        var card = card("card-a", "A", null);
        card.setApplicationSource(new Card.ApplicationSource("other", "command", 1));
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source, plan,
            targets(Map.of(new CardKey("old-card", "A"), card)), DELIVERY))
            .hasMessageContaining("TARGET_CARD_RELATION_MISMATCH");
        card.setApplicationSource(null);
        var spec = card.getSpec();
        card.setSpec(new Card.Spec("other-instance", spec.cardDesignId(), spec.designName(), spec.qsoSnapshots(),
            spec.stage(), false, false, null, null, null, null, null, null));
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source, plan,
            targets(Map.of(new CardKey("old-card", "A"), card)), DELIVERY))
            .hasMessageContaining("TARGET_CARD_RELATION_MISMATCH");
    }

    @Test
    void exactExistingBindingIsReusableButWrongSourceGroupIsRejected() {
        var source = exchange("已通过", true, "old-card", "A");
        var plan = entry(source, CardApplication.State.COMPLETED,
            List.of(new CardBinding("old-card", null, "A")), List.of());
        var card = card("card-a", "A", null);
        var targets = targets(Map.of(new CardKey("old-card", "A"), card));
        var first = V2ApplicationConversion.convert(source, plan, targets, DELIVERY);
        card.setApplicationSource(first.cardLinks().getFirst().source());
        var retry = V2ApplicationConversion.convert(source, plan, targets, DELIVERY);
        assertThat(retry.cardLinks()).isEqualTo(first.cardLinks());
        assertThat(retry.application().getMetadata().getName()).isEqualTo(first.application().getMetadata().getName());

        source.getData().put("apiVersion", "other.example/v1alpha1");
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source, plan, targets, DELIVERY))
            .hasMessageContaining("SOURCE_IDENTITY_MISMATCH");
    }

    @Test
    void currentQsoMustMatchApplicantAndSnapshotDoesNotFollowLaterEdits() {
        var source = qsl();
        var plan = entry(source, CardApplication.State.APPROVED, List.of(), List.of(new UncreatedItem("Q1", "A")));
        var targets = targets(Map.of());
        var converted = V2ApplicationConversion.convert(source, plan, targets, DELIVERY).application();
        var qso = targets.qsos().get("Q1");
        qso.setBusinessRevision("later-revision");
        var old = qso.getSpec();
        var changed = JsonUtils.jsonToObject("{\"stationCallsign\":\"BI0TST\",\"call\":\"BG0OTHER\"}", QsoFields.class);
        qso.setSpec(new Qso.Spec(SCOPE, old.activityId(), changed, null, null, null, null));
        assertThat(converted.getSpec().selections().getFirst().qsoRevision()).isEqualTo("revision-Q1");
        assertThat(converted.getSpec().selections().getFirst().qso().call()).isEqualTo("BG0TST/P");
        assertThatThrownBy(() -> V2ApplicationConversion.convert(source, plan, targets, DELIVERY))
            .hasMessageContaining("TARGET_QSO_CALLSIGN_MISMATCH");
    }

    private static Entry entry(Unstructured source, CardApplication.State target,
                                List<CardBinding> bindings, List<UncreatedItem> uncreated) {
        return new Entry(new V2SourceReader.SourceName(source.getKind(), source.getMetadata().getName()),
            CardApplication.State.APPROVED, target, bindings, uncreated, List.of());
    }

    private static V2ApplicationConversion.Targets targets(Map<CardKey, Card> cards) {
        var designs = new LinkedHashMap<String, CardDesign>();
        for (String name : List.of("A", "B")) {
            var value = new CardDesign();
            value.setMetadata(RequestIdentity.metadata("design-" + name));
            value.setSpec(new CardDesign.Spec(SCOPE, name, new CardDesign.Usages(true, true, true), null,
                true, false, 3L, 100, null, null, null, null));
            designs.put(name, value);
        }
        var qsos = new LinkedHashMap<String, Qso>();
        for (String name : List.of("Q1", "Q2", "Q3")) { qsos.put(name, qso(name)); }
        return new V2ApplicationConversion.Targets(SCOPE, "BI0TST", ZoneId.of("Asia/Shanghai"), designs, qsos, cards);
    }

    private static Qso qso(String name) {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata("new-" + name));
        value.setBusinessRevision("revision-" + name);
        var fields = JsonUtils.jsonToObject("""
            {"stationCallsign":"BI0TST","call":"BG0TST/P","qsoDate":"2026-09-01","timeOn":"12:00:00","mode":"CW","band":"20m"}
            """, QsoFields.class);
        value.setSpec(new Qso.Spec(SCOPE, "activity", fields, null, null, null, null));
        return value;
    }

    private static Card card(String id, String design, Qso qso) {
        var value = new Card();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new Card.Spec(SCOPE, "design-" + design, design,
            qso == null ? List.of() : List.of(new Card.QsoSnapshot(qso.getMetadata().getName(), "activity", qso.getSpec().fields(), null)),
            Card.Stage.CREATION, false, false, null, null, "迁移操作者不应成为历史建卡人", SUBMITTED, null, null));
        if (qso == null) {
            value.setEyeball(new Card.EyeballSnapshot(null,
                new EyeballFields("BI0TST", "BG0TST/P", null, null, null, null)));
        }
        return value;
    }

    private static Unstructured exchange(String review, boolean created, String card, String versions) {
        return source("ExchangeRequest", Map.of("sceneType", "ONLINE_EYEBALL", "callSign", "BG0TST/P",
            "cardVersion", versions, "email", "synthetic@example.invalid", "remarks", "原文保留"),
            Map.of("reviewStatus", review, "cardCreated", created, "createdCardRecordName", card,
                "reviewedBy", "旧审核人", "reviewedAt", "2026-10-02 12:00:00", "reviewReason", "历史审核说明",
                "reviewMailStatus", "SENT"));
    }

    private static Unstructured qsl() {
        var items = new ArrayList<Map<String, String>>();
        for (String qso : List.of("Q1", "Q2", "Q3")) { items.add(Map.of("qsoRecordName", qso, "cardVersion", "A")); }
        return source("QslCardRequest", Map.of("callSign", "BG0TST/P", "qsoItems", items,
            "submittedAt", "2026-10-01 12:00:00"), Map.of("reviewedAt", "2026-10-02 12:00:00"));
    }

    private static Unstructured source(String kind, Map<String, ?> spec, Map<String, ?> status) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", new LinkedHashMap<>(Map.of("name", "old-request", "creationTimestamp", SUBMITTED.toString())));
        data.put("spec", new LinkedHashMap<>(spec));
        data.put("status", new LinkedHashMap<>(status));
        return new Unstructured(data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Unstructured source, String field) {
        return (Map<String, Object>) source.getData().get(field);
    }
}
