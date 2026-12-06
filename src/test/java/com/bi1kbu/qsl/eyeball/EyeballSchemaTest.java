package com.bi1kbu.qsl.eyeball;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardReplyModels;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class EyeballSchemaTest {
    @Test
    void responseKeepsOptionalFieldsExplicitUnderHostNonNullDefault() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder()
            .changeDefaultPropertyInclusion(value -> value.withValueInclusion(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
        var fields = new EyeballFields("BI1ABC", "BG1ABC", "2026-10-26", "12:34", null, null);
        var view = new EyeballModels.View("exchange", "instance", 1L, null, fields,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, false);
        var json = mapper.valueToTree(view);
        assertThat(json.has("source")).isTrue();
        assertThat(json.get("source").isNull()).isTrue();
        assertThat(json.path("kind").asText()).isEqualTo("ONLINE");
        assertThat(json.has("offline")).isTrue();
        assertThat(json.get("offline").isNull()).isTrue();
        assertThat(json.get("activity").isNull()).isTrue();
        for (String name : List.of("location", "message", "myCity", "myCityIntl")) {
            assertThat(json.path("fields").has(name)).as(name).isTrue();
            assertThat(json.path("fields").get(name).isNull()).as(name).isTrue();
        }
        assertThat(json.path("fields").has("callSubject")).isFalse();
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void absentConfirmedSubjectPreservesThePublishedEyeballReplyDigest() {
        var input = new CardReplyModels.ReplyEyeball("request", "design", 1L, 2L, EyeballExchange.Kind.OFFLINE,
            new EyeballFields("BI1ABC", "BG1ABC/P", "2026-10-26", "12:34", null, null), "现场", "人工核对");
        String legacy = """
            {"requestId":"request","cardDesignId":"design","designVersion":1,"receivedVersion":2,"kind":"OFFLINE","fields":{"stationCallsign":"BI1ABC","call":"BG1ABC/P","exchangeDate":"2026-10-26","exchangeTime":"12:34","location":null,"message":null,"myCity":null,"myCityIntl":null},"occasion":"现场","reason":"人工核对"}
            """.strip();
        assertThat(RequestIdentity.digest("EYEBALL", "received", JsonUtils.objectToJson(input)))
            .isEqualTo(RequestIdentity.digest("EYEBALL", "received", legacy));
    }

    @Test
    void onlineSummaryKeepsAdditionalOfflineFactsExplicitlyNullUnderHostNonNullDefault() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder()
            .changeDefaultPropertyInclusion(value -> value.withValueInclusion(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)).build();
        var value = exchange();
        var summary = mapper.valueToTree(EyeballModels.Summary.from(value));
        assertThat(summary.path("kind").asText()).isEqualTo("ONLINE");
        for (String field : List.of("occasion", "ownGiving", "partnerGiving", "activity")) {
            assertThat(summary.has(field)).as(field).isTrue();
            assertThat(summary.get(field).isNull()).as(field).isTrue();
        }
        assertThat(summary.has("source")).isFalse();
        assertThat(summary.has("offline")).isFalse();
    }

    @Test
    void registrationEnumsRequireNamesAndKeepOmittedOrNullFactsUnknown() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        for (String token : List.of("0", "1", "\"0\"", "\"1\"", "true", "\"UNKNOWN_KIND\"")) {
            assertThatThrownBy(() -> mapper.readValue("{\"kind\":" + token + "}", EyeballModels.Create.class))
                .isInstanceOf(tools.jackson.databind.DatabindException.class);
        }
        for (String field : List.of("ownGiving", "partnerGiving")) {
            for (String token : List.of("0", "1", "2", "\"0\"", "\"1\"", "\"2\"", "true")) {
                assertThatThrownBy(() -> mapper.readValue("{\"offline\":{\"occasion\":\"场合\",\"" + field + "\":" + token + "}}",
                    EyeballModels.Create.class)).isInstanceOf(tools.jackson.databind.DatabindException.class);
            }
        }
        assertThat(mapper.readValue("{}", EyeballModels.Create.class).kind()).isNull();
        assertThat(mapper.readValue("{\"kind\":null}", EyeballModels.Create.class).kind()).isNull();
        var absentGiving = mapper.readValue("{\"kind\":\"OFFLINE\",\"offline\":{\"occasion\":\"场合\"}}", EyeballModels.Create.class);
        assertThat(absentGiving.offline().ownGiving()).isNull();
        var nullGiving = mapper.readValue("{\"kind\":\"OFFLINE\",\"offline\":{\"occasion\":\"场合\",\"partnerGiving\":null}}", EyeballModels.Create.class);
        assertThat(nullGiving.offline().partnerGiving()).isNull();
        assertThat(mapper.readValue("{\"kind\":\"ONLINE\"}", EyeballModels.Create.class).kind()).isEqualTo(EyeballExchange.Kind.ONLINE);
        assertThat(mapper.readValue("{\"ownGiving\":\"GIVEN\",\"partnerGiving\":\"NOT_GIVEN\"}", EyeballExchange.Offline.class))
            .isEqualTo(new EyeballExchange.Offline(null, EyeballExchange.Giving.GIVEN, EyeballExchange.Giving.NOT_GIVEN, null));
    }

    @Test
    void schemaKeepsOptionalFactsNullableAndCivilDateAsText() {
        JsonNode schema = Scheme.buildFromType(EyeballExchange.class).openApiSchema();
        JsonNode exchange = resolve(schema, schema);
        JsonNode spec = resolve(schema, exchange.path("properties").path("spec"));
        assertThat(spec.path("properties").path("source").path("nullable").asBoolean()).isTrue();
        JsonNode fields = resolve(schema, spec.path("properties").path("fields"));
        assertThat(fields.path("properties").path("exchangeDate").path("type").asText()).isEqualTo("string");
        for (String name : List.of("location", "message", "myCity", "myCityIntl", "callSubject")) {
            assertThat(fields.path("properties").path(name).path("nullable").asBoolean()).as(name).isTrue();
        }
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void haloStorageRoundTripRetainsOriginalFactsDigestAndPendingAudit() {
        var value = new EyeballExchange();
        value.setMetadata(RequestIdentity.metadata("eyeball-storage"));
        value.setSpec(new EyeballExchange.Spec("a", null,
            new EyeballFields("BI1KBU/P", "F/JA1ABC/P", "0001-01-01", "23:59:00", null, "中文留言",
                null, null, "JA1ABC"),
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        value.setCreationDigest("original-digest");
        value.setPendingAudit(new AuditEvent("eyeball-storage:create", Instant.EPOCH, "alice", "a",
            "EyeballExchange", "eyeball-storage", "CREATE", List.of(new AuditEvent.Change("fields.message", null, "中文留言"))));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(value), EyeballExchange.class);
        assertThat(restored.getSpec()).isEqualTo(value.getSpec());
        assertThat(restored.getSpec().fields().callSubject()).isEqualTo("JA1ABC");
        assertThat(restored.getCreationDigest()).isEqualTo("original-digest");
        assertThat(restored.getPendingAudit()).isEqualTo(value.getPendingAudit());
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void offlineBranchRoundTripsWithoutChangingOldSpecOrMixingNotesIntoExchangeFields() throws Exception {
        var value = exchange();
        value.setOffline(new EyeballExchange.Offline("现场活动", EyeballExchange.Giving.UNKNOWN,
            EyeballExchange.Giving.NOT_GIVEN, "后台独立备注"));
        String stored = JsonUtils.objectToJson(value);
        var restored = JsonUtils.jsonToObject(stored, EyeballExchange.class);
        assertThat(restored.kind()).isEqualTo(EyeballExchange.Kind.OFFLINE);
        assertThat(restored.getOffline()).isEqualTo(value.getOffline());
        assertThat(restored.getSpec()).isEqualTo(value.getSpec());
        assertThat(restored.getSpec().fields().message()).isEqualTo("卡面留言");
        assertThat(JsonUtils.mapper().readTree(stored).path("spec").has("offline")).isFalse();
        JsonNode schema = Scheme.buildFromType(EyeballExchange.class).openApiSchema();
        JsonNode offline = resolve(schema, resolve(schema, schema).path("properties").path("offline"));
        JsonNode giving = resolve(schema, offline.path("properties").path("ownGiving"));
        assertThat(giving.path("type").asText()).isEqualTo("string");
    }

    private static EyeballExchange exchange() {
        var value = new EyeballExchange();
        value.setMetadata(RequestIdentity.metadata("exchange"));
        value.getMetadata().setVersion(1L);
        value.setSpec(new EyeballExchange.Spec("instance", null,
            new EyeballFields("BI1ABC", "BG1ABC", "2026-10-26", "12:34", null, "卡面留言"),
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        return value;
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) { return definition; }
        return schema.at(definition.path("$ref").asText().substring(1));
    }
}
