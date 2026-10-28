package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import run.halo.app.extension.Scheme;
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
        card.setSpec(new Card.Spec("instance", "design", "batch", "测试卡款", List.of(),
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
