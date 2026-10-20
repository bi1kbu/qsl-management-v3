package com.bi1kbu.qsl.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.Card;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class AuditSchemaTest {
    @Test
    void pendingCardAuditSchemaAllowsExplicitNullBeforeAndAfter() {
        JsonNode schema = Scheme.buildFromType(Card.class).openApiSchema();
        JsonNode card = resolve(schema, schema);
        JsonNode event = resolve(schema, card.path("properties").path("pendingAudit"));
        assertNullableChanges(schema, event);
    }

    @Test
    void dailyAuditSchemaAllowsTheSameNullValuesAfterDelivery() {
        JsonNode schema = Scheme.buildFromType(DailyAudit.class).openApiSchema();
        JsonNode day = resolve(schema, schema);
        JsonNode spec = resolve(schema, day.path("properties").path("spec"));
        JsonNode event = resolve(schema, spec.path("properties").path("entries").path("items"));
        assertNullableChanges(schema, event);
    }

    @Test
    void extensionStorageMapperPreservesNullAndDoesNotInventPreviousOrClearedValues() {
        var event = new AuditEvent("card-a:create", Instant.parse("2026-10-18T02:00:00Z"),
            "alice", "instance-a", "Card", "card-a", "CREATE", List.of(
                new AuditEvent.Change("createdField", null, "known"),
                new AuditEvent.Change("clearedField", "known", null)));
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("card-a"));
        card.setPendingAudit(event);
        JsonNode pendingJson = JsonUtils.mapper().valueToTree(card);
        assertExplicitNulls(pendingJson.path("pendingAudit"));
        assertThat(JsonUtils.jsonToObject(JsonUtils.objectToJson(card), Card.class).getPendingAudit())
            .isEqualTo(event);

        var day = new DailyAudit();
        day.setMetadata(RequestIdentity.metadata("audit-2026-10-18"));
        day.setSpec(new DailyAudit.Spec(LocalDate.of(2026, 10, 18), List.of(event)));
        JsonNode dayJson = JsonUtils.mapper().valueToTree(day);
        assertExplicitNulls(dayJson.path("spec").path("entries").path(0));
        assertThat(JsonUtils.jsonToObject(JsonUtils.objectToJson(day), DailyAudit.class).getSpec().entries())
            .containsExactly(event);
    }

    private static void assertNullableChanges(JsonNode schema, JsonNode event) {
        JsonNode change = resolve(schema, event.path("properties").path("changes").path("items"));
        for (String field : List.of("before", "after")) {
            JsonNode property = change.path("properties").path(field);
            assertThat(property.path("type").asText()).as(field + " value type").isEqualTo("string");
            assertThat(property.path("nullable").asBoolean()).as(field + " permits explicit null").isTrue();
        }
    }

    private static void assertExplicitNulls(JsonNode event) {
        assertThat(event.path("changes").path(0).path("before").isNull()).isTrue();
        assertThat(event.path("changes").path(0).path("after").asText()).isEqualTo("known");
        assertThat(event.path("changes").path(1).path("before").asText()).isEqualTo("known");
        assertThat(event.path("changes").path(1).path("after").isNull()).isTrue();
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) {
            return definition;
        }
        String reference = definition.path("$ref").asText();
        assertThat(reference).startsWith("#/components/schemas/");
        JsonNode resolved = schema.at(reference.substring(1));
        assertThat(resolved.isMissingNode()).as(reference + " resolves").isFalse();
        return resolved;
    }
}
