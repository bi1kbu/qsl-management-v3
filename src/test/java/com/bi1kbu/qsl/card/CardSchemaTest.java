package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.eyeball.EyeballActivity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URL;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.openapi4j.core.model.v3.OAI3;
import org.openapi4j.core.model.v3.OAI3Context;
import org.openapi4j.schema.validator.ValidationContext;
import org.openapi4j.schema.validator.ValidationData;
import org.openapi4j.schema.validator.v3.SchemaValidator;
import run.halo.app.extension.Scheme;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

class CardSchemaTest {
    @ParameterizedTest
    @EnumSource(value = Card.HandoverStatus.class, names = {"NOT_HANDED_OVER", "UNKNOWN"})
    @SuppressWarnings({"removal", "deprecation"})
    void persistedNonActualHandoverTimesAreExplicitNullAndPermittedByStorageSchema(Card.HandoverStatus status) {
        var card = card(EyeballExchange.Kind.OFFLINE, "现场交换");
        card.setHandover(new Card.Handover(status, null, null, "alice", Instant.EPOCH));
        JsonNode stored = JsonUtils.mapper().valueToTree(card);
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        JsonNode handover = resolve(schema, resolve(schema, schema).path("properties").path("handover"));
        assertThat(stored.path("handover").path("status").asText()).isEqualTo(status.name());
        for (String field : List.of("date", "time")) {
            assertExplicitNullAllowed(stored.path("handover"), handover, field);
        }
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void publishedOnlineSnapshotKeepsExplicitNullOccasionLegalWhenWritingItsCard() {
        var card = card(EyeballExchange.Kind.ONLINE, null);
        JsonNode stored = JsonUtils.mapper().valueToTree(card);
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        JsonNode eyeball = resolve(schema, resolve(schema, schema).path("properties").path("eyeball"));
        assertThat(stored.path("eyeball").path("kind").asText()).isEqualTo("ONLINE");
        assertExplicitNullAllowed(stored.path("eyeball"), eyeball, "occasion");
    }

    @Test
    void externalPrintContentReadsStoredActivityAndQthThroughTheCardDetailJson() throws Exception {
        var card = card(EyeballExchange.Kind.OFFLINE, "上午交流");
        var activity = new EyeballActivity.Snapshot("eyeball-activity-test", "周末换卡");
        var fields = new EyeballFields("BI1ABC", "BG1ABC", "2026-10-26", "12:34",
            "交换地点原文", "卡面留言", "北京", "Beijing");
        card.setEyeball(new Card.EyeballSnapshot("exchange", fields, EyeballExchange.Kind.OFFLINE,
            "上午交流", activity));
        var stored = Unstructured.OBJECT_MAPPER.valueToTree(card);
        assertNativeStorageAccepts(stored);
        var restored = Unstructured.OBJECT_MAPPER.treeToValue(stored, Card.class);
        JsonNode read = Unstructured.OBJECT_MAPPER.valueToTree(CardModels.CardView.from(restored, null));
        assertThat(read.at("/eyeball/activity/id").asText()).isEqualTo(activity.id());
        assertThat(read.at("/eyeball/activity/name").asText()).isEqualTo(activity.name());
        assertThat(read.at("/eyeball/fields/myCity").asText()).isEqualTo("北京");
        assertThat(read.at("/eyeball/fields/myCityIntl").asText()).isEqualTo("Beijing");
        assertThat(read.at("/eyeball/fields/location").asText()).isEqualTo("交换地点原文");
        assertThat(read.at("/eyeball/occasion").asText()).isEqualTo("上午交流");
        assertThat(read.path("qsoSnapshots").isEmpty()).isTrue();
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void receivedReplyAndInitialLinkPersistWithoutInventingAnExchangeOrOptionalFacts() {
        var card = card(EyeballExchange.Kind.ONLINE, null);
        card.setEyeball(new Card.EyeballSnapshot(null, card.getEyeball().fields(), EyeballExchange.Kind.ONLINE, null));
        card.setReceivedReply(new Card.ReceivedReply("received", "R-000001", "original-command"));
        card.setReceivedLinks(List.of(new Card.ReceivedLink("request", "received", "R-000001", null,
            4L, null, "alice", Instant.EPOCH, null)));
        JsonNode stored = JsonUtils.mapper().valueToTree(card);
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        JsonNode root = resolve(schema, schema);
        JsonNode eyeball = resolve(schema, root.path("properties").path("eyeball"));
        assertExplicitNullAllowed(stored.path("eyeball"), eyeball, "exchangeId");
        JsonNode link = resolve(schema, root.path("properties").path("receivedLinks").path("items"));
        for (String field : List.of("cardVersion", "reason", "unlink")) {
            assertThat(stored.path("receivedLinks").get(0).has(field)).as(field + " is omitted when not applicable").isFalse();
            assertThat(link.path("properties").has(field)).as(field + " is represented by the storage schema").isTrue();
            for (JsonNode required : link.path("required")) {
                assertThat(required.asText()).as(field + " may be omitted by storage serialization").isNotEqualTo(field);
            }
        }
        Card restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(card), Card.class);
        assertThat(restored.getReceivedReply()).isEqualTo(card.getReceivedReply());
        assertThat(restored.getReceivedLinks()).isEqualTo(card.getReceivedLinks());
        assertThat(restored.currentExchangeId()).isNull();
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void cardDesignIsTheOnlyInventoryIdentityInStorageAndReadProjections() {
        var card = card(EyeballExchange.Kind.ONLINE, null);
        JsonNode stored = JsonUtils.mapper().valueToTree(card);
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        JsonNode spec = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        assertThat(stored.path("spec").path("cardDesignId").asText()).isEqualTo("design");
        assertThat(stored.path("spec").has("batchId")).isFalse();
        assertThat(spec.path("properties").has("batchId")).isFalse();
        for (Object projection : List.of(CardModels.CardView.from(card, null),
            CardModels.CardSummary.from(card), CardModels.CardListItem.from(card, CardQuery.Delivery.UNPACKED))) {
            JsonNode json = JsonUtils.mapper().valueToTree(projection);
            assertThat(json.path("cardDesignId").asText()).isEqualTo("design");
            assertThat(json.has("batchId")).isFalse();
        }
        Card restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(card), Card.class);
        assertThat(restored.getSpec()).isEqualTo(card.getSpec());
        assertThat(restored.getEyeball()).isEqualTo(card.getEyeball());
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void historicalUnknownsRoundTripWithoutInventingCreationProductionOrHandoverFacts() throws Exception {
        var card = card(EyeballExchange.Kind.OFFLINE, null);
        card.setSpec(new Card.Spec("instance", "design", "测试卡款", List.of(), Card.Stage.MADE,
            false, false, null, null, null, null, null, null));
        card.setEyeball(new Card.EyeballSnapshot(null, new EyeballFields(null, null, null, null, null, null),
            EyeballExchange.Kind.OFFLINE, null));
        card.setProduction(new Card.Production(null, null, null));
        card.setHandover(new Card.Handover(Card.HandoverStatus.UNKNOWN, null, null, null, null));
        card.setNote(new Card.Note("已打包，寄送前须重新核对", null, null));
        JsonNode stored = JsonUtils.mapper().valueToTree(card);
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        JsonNode root = resolve(schema, schema);
        JsonNode handover = resolve(schema, root.path("properties").path("handover"));
        for (String field : List.of("date", "time", "actor", "at")) {
            assertExplicitNullAllowed(stored.path("handover"), handover, field);
        }
        JsonNode eyeball = resolve(schema, root.path("properties").path("eyeball"));
        JsonNode fields = resolve(schema, eyeball.path("properties").path("fields"));
        for (String field : List.of("stationCallsign", "call", "exchangeDate", "exchangeTime")) {
            assertExplicitNullAllowed(stored.path("eyeball").path("fields"), fields, field);
        }
        JsonNode production = resolve(schema, root.path("properties").path("production"));
        for (String field : List.of("method", "actor", "at")) {
            assertExplicitNullAllowed(stored.path("production"), production, field);
        }
        for (var object : java.util.Map.of("spec", List.of("createdBy", "createdAt", "updatedBy", "updatedAt"),
            "note", List.of("actor", "at")).entrySet()) {
            JsonNode definition = resolve(schema, root.path("properties").path(object.getKey()));
            for (String field : object.getValue()) {
                assertThat(stored.path(object.getKey()).has(field)).as(field + " is omitted when unknown").isFalse();
                for (JsonNode required : definition.path("required")) {
                    assertThat(required.asText()).as(field + " may be omitted").isNotEqualTo(field);
                }
            }
        }
        Card restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(card), Card.class);
        assertThat(restored.getSpec()).isEqualTo(card.getSpec());
        assertThat(restored.getNote()).isEqualTo(card.getNote());
        assertThat(restored.getEyeball()).isEqualTo(card.getEyeball());
        assertThat(restored.getProduction()).isEqualTo(card.getProduction());
        assertThat(restored.handoverLocksContent()).isTrue();
        assertThat(CardModels.CardView.from(restored, null).createdAt()).isNull();
        assertThat(CardModels.CardListItem.from(restored, CardQuery.Delivery.OFFLINE_UNKNOWN).identity().stationCallsigns()).isEmpty();
        assertThat(CardQuery.snapshotCallSubjectSearch(restored)).isEmpty();
        assertThat(ReceivedCardLinks.calls(restored)).isEmpty();
        assertNativeStorageAccepts(stored);
    }

    @ParameterizedTest
    @EnumSource(Card.ProductionMethod.class)
    @NullSource
    void nativeStorageAcceptsKnownAndHistoricallyUnknownProductionMethods(Card.ProductionMethod method)
        throws Exception {
        var card = card(EyeballExchange.Kind.OFFLINE, null);
        card.setProduction(new Card.Production(method, null, null));
        JsonNode stored = Unstructured.OBJECT_MAPPER.valueToTree(card);
        assertNativeStorageAccepts(stored);
        assertThat(Unstructured.OBJECT_MAPPER.treeToValue(stored, Card.class).getProduction().method())
            .isEqualTo(method);
    }

    @Test
    void nativeEyeballSnapshotKeepsOptionalSubjectThroughBackupSerialization() throws Exception {
        var card = card(EyeballExchange.Kind.ONLINE, null);
        JsonNode old = Unstructured.OBJECT_MAPPER.valueToTree(card);
        assertNativeStorageAccepts(old);
        assertThat(old.at("/eyeball/fields").has("callSubject")).isFalse();
        assertThat(Unstructured.OBJECT_MAPPER.treeToValue(old, Card.class).getEyeball().fields().callSubject()).isNull();

        card.setEyeball(new Card.EyeballSnapshot(null,
            new EyeballFields("BI1ABC", "F/BG1ABC/P", "2026-10-26", "12:34", null, null, null, null, "BG1ABC")));
        JsonNode stored = Unstructured.OBJECT_MAPPER.valueToTree(card);
        assertNativeStorageAccepts(stored);
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(card), Card.class);
        assertThat(restored.getEyeball()).isEqualTo(card.getEyeball());
        assertThat(restored.counterpartSubjects()).containsExactly("BG1ABC");
    }

    @Test
    void nativeStorageStillRejectsUnknownProductionMethodStringsBeforeSchemaValidation() {
        var card = card(EyeballExchange.Kind.OFFLINE, null);
        card.setProduction(new Card.Production(null, null, null));
        ObjectNode stored = Unstructured.OBJECT_MAPPER.valueToTree(card);
        ((ObjectNode) stored.path("production")).put("method", "INVALID");
        assertThatThrownBy(() -> Unstructured.OBJECT_MAPPER.convertValue(stored, Card.class))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("ProductionMethod");
    }

    @Test
    void nativeStorageRetainsExplicitPreissueAndIssuanceThroughBackupRoundTrip() throws Exception {
        var card = card(EyeballExchange.Kind.OFFLINE, null);
        card.setEyeball(new Card.EyeballSnapshot(null, new EyeballFields(null, null, null, null, null, null),
            EyeballExchange.Kind.OFFLINE, null, null));
        card.setPreissue(new Card.Preissue("request", "digest", 10, 3, null));
        var blank = Unstructured.OBJECT_MAPPER.valueToTree(card);
        assertNativeStorageAccepts(blank);
        assertThat(blank.at("/preissue/issue").isNull()).isTrue();
        assertThat(blank.has("preissuedBlank")).isFalse();
        var restored = Unstructured.OBJECT_MAPPER.treeToValue(blank, Card.class);
        assertThat(restored.isPreissuedBlank()).isTrue();
        assertThat(restored.getPreissue()).isEqualTo(card.getPreissue());
        assertThat(CardModels.CardListItem.from(restored, CardQuery.Delivery.UNPACKED).identity().calls()).isEmpty();
        card.setPreissue(new Card.Preissue("request", "digest", 10, 3,
            new Card.PreissueIssuance("issue-request", "issue-digest", "alice", Instant.EPOCH)));
        var issued = Unstructured.OBJECT_MAPPER.valueToTree(card);
        assertNativeStorageAccepts(issued);
        var issuedRestored = Unstructured.OBJECT_MAPPER.treeToValue(issued, Card.class);
        assertThat(issuedRestored.isPreissuedBlank()).isFalse();
        assertThat(issuedRestored.getPreissue()).isEqualTo(card.getPreissue());
        assertThat(CardModels.CardView.from(issuedRestored, null).preissue()).isEqualTo(card.getPreissue());
    }

    private static void assertNativeStorageAccepts(JsonNode input) throws Exception {
        // Use Halo's conversion order, because nullable enum schemas alone do not prove a write is accepted.
        Card converted = Unstructured.OBJECT_MAPPER.treeToValue(input, Card.class);
        JsonNode persisted = Unstructured.OBJECT_MAPPER.valueToTree(converted);
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        var context = new ValidationContext<OAI3>(new OAI3Context(new URL("file:/"), schema));
        context.setFastFail(false);
        var validation = new ValidationData<>();
        new SchemaValidator(context, null, schema).validate(persisted, validation);
        assertThat(validation.isValid()).as("Halo's native Card storage validation: %s", validation.results()).isTrue();
    }

    private static void assertExplicitNullAllowed(JsonNode stored, JsonNode objectSchema, String field) {
        assertThat(stored.has(field)).as(field + " is explicitly serialized by Halo storage mapper").isTrue();
        assertThat(stored.get(field).isNull()).as(field + " preserves its explicit null value").isTrue();
        JsonNode property = objectSchema.path("properties").path(field);
        assertThat(property.path("type").asText()).as(field + " remains a text field").isEqualTo("string");
        assertThat(property.path("nullable").asBoolean())
            .as(field + " schema must accept the explicit null produced by storage serialization").isTrue();
    }

    private static Card card(EyeballExchange.Kind kind, String occasion) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("card-schema"));
        card.setSpec(new Card.Spec("instance", "design", "测试卡款", List.of(),
            Card.Stage.CREATION, false, false, null, null, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        card.setEyeball(new Card.EyeballSnapshot("exchange", new EyeballFields("BI1ABC", "BG1ABC",
            "2026-10-26", "12:34", null, null), kind, occasion));
        return card;
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) { return definition; }
        String reference = definition.path("$ref").asText();
        assertThat(reference).startsWith("#/components/schemas/");
        JsonNode resolved = schema.at(reference.substring(1));
        assertThat(resolved.isMissingNode()).as(reference + " resolves").isFalse();
        return resolved;
    }
}
