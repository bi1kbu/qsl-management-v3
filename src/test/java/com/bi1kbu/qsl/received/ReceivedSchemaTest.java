package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class ReceivedSchemaTest {
    @Test
    void schemaPersistsNumericSequenceAndCivilDateAndMarksUnknownFactsNullable() {
        JsonNode schema = Scheme.buildFromType(ReceivedItem.class).openApiSchema();
        JsonNode item = resolve(schema, schema);
        JsonNode spec = resolve(schema, item.path("properties").path("spec"));
        assertThat(spec.path("properties").path("sequence").path("type").asText()).isEqualTo("integer");
        JsonNode fields = resolve(schema, spec.path("properties").path("fields"));
        assertThat(fields.path("properties").path("receivedDate").path("type").asText()).isEqualTo("string");
        assertThat(fields.path("properties").has("receivedTime")).isFalse();
        for (String field : List.of("call", "name", "note", "source")) {
            assertThat(fields.path("properties").path(field).path("nullable").asBoolean()).as(field).isTrue();
        }
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void haloStorageRoundTripRetainsNumberFactsDigestDeletionAndPendingAudit() {
        var value = new ReceivedItem();
        value.setMetadata(RequestIdentity.metadata("received-storage"));
        value.setSpec(new ReceivedItem.Spec("a", 1000000L,
            new ReceivedFields(ReceivedItem.Kind.OTHER, null, "0001-01-01", "中文纪念物", null),
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        value.setSoftDeleted(true);
        value.setCreationDigest("original-command");
        value.setMatchPending(true);
        var move = new ReceivedCardMove(UUID.randomUUID().toString(), "card-a", 1L, "card-b", 2L, 3L,
            "选错卡片", "alice", Instant.EPOCH, null);
        value.setCardMoves(List.of(move));
        value.setPendingAudit(new AuditEvent("received-storage:create", Instant.EPOCH, "alice", "a",
            "ReceivedItem", "received-storage", "CREATE", List.of(new AuditEvent.Change("sequence", null, "1000000"))));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(value), ReceivedItem.class);
        assertThat(restored.getSpec()).isEqualTo(value.getSpec());
        assertThat(restored.isSoftDeleted()).isTrue();
        assertThat(restored.getCreationDigest()).isEqualTo("original-command");
        assertThat(restored.getPendingAudit()).isEqualTo(value.getPendingAudit());
        assertThat(restored.isMatchPending()).isTrue();
        assertThat(restored.getCardMoves()).containsExactly(move);
        assertThat(restored.pendingMoveCards()).containsExactlyInAnyOrder("card-a", "card-b");
        assertThat(restored.getImages()).isEmpty();
        assertThat(restored.getImageHistory()).isEmpty();
    }

    @Test
    void hostNonNullSerializationStillExpressesUnknownOtherFactsAndOptionalNames() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder()
            .changeDefaultPropertyInclusion(value -> value.withValueInclusion(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
        var fields = new ReceivedFields(ReceivedItem.Kind.OTHER, null, "2026-10-27", null, null);
        var json = mapper.valueToTree(fields);
        for (String field : List.of("call", "name", "note", "source")) {
            assertThat(json.has(field)).as(field).isTrue();
            assertThat(json.get(field).isNull()).as(field).isTrue();
        }
        var image = mapper.valueToTree(new ReceivedImage("attachment", "/images/item.jpg", "文件.jpg",
            ReceivedImage.Side.FRONT, null));
        assertThat(image.has("purpose")).isTrue();
        assertThat(image.get("purpose").isNull()).isTrue();
    }

    @Test
    void imageSideRequiresNamedJsonAndRetainsAbsentPurposeAsUnknown() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        for (String token : List.of("0", "1", "2", "\"0\"", "true", "\"UNKNOWN\"", "\"front\"")) {
            assertThatThrownBy(() -> mapper.readValue("{\"side\":" + token + "}", ReceivedModels.ImageInput.class))
                .isInstanceOf(tools.jackson.databind.DatabindException.class);
        }
        for (var side : ReceivedImage.Side.values()) {
            var input = mapper.readValue("{\"attachmentName\":\"a\",\"side\":\"" + side.name() + "\"}",
                ReceivedModels.ImageInput.class);
            assertThat(input.side()).isEqualTo(side);
            assertThat(input.purpose()).isNull();
        }
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) { return definition; }
        return schema.at(definition.path("$ref").asText().substring(1));
    }
}
