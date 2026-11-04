package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class ActivitySchemaTest {
    private static final List<String> FIELDS = List.of("myRig", "myAntenna", "myFeedline", "txPwr",
        "myCity", "myGridsquare");

    @Test
    void templateSchemaAllowsExplicitNullForEveryUnknownStationField() {
        JsonNode schema = Scheme.buildFromType(Activity.class).openApiSchema();
        JsonNode activity = resolve(schema, schema);
        JsonNode details = resolve(schema, activity.path("properties").path("details"));
        JsonNode template = resolve(schema, details.path("properties").path("template"));
        for (String field : FIELDS) {
            JsonNode property = template.path("properties").path(field);
            assertThat(property.path("type").asText()).as(field + " value type").isEqualTo("string");
            assertThat(property.path("nullable").asBoolean()).as(field + " permits explicit null").isTrue();
        }
    }

    @Test
    void candidateSchemaUsesArraysAndLegacyTemplateRemainsReadable() {
        JsonNode schema = Scheme.buildFromType(Activity.class).openApiSchema();
        JsonNode activity = resolve(schema, schema);
        JsonNode details = resolve(schema, activity.path("properties").path("details"));
        JsonNode candidates = resolve(schema, details.path("properties").path("candidates"));
        for (String field : List.of("rigs", "antennas", "feedlines", "powers", "cities", "gridsquares")) {
            JsonNode property = resolve(schema, candidates.path("properties").path(field));
            assertThat(property.path("type").asText()).isEqualTo("array");
            assertThat(property.path("items").path("type").asText()).isEqualTo("string");
        }
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void haloStorageMapperPreservesExplicitUnknownValuesAndKnownTemplateFacts() throws Exception {
        // This test intentionally uses Halo's actual storage mapper, as the schema boundary requires.
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata("activity-schema"));
        activity.setSpec(new Activity.Spec("instance-a", "活动", false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        activity.setDetails(new Activity.Details(null, null, null, null, Activity.Template.empty(), false));
        JsonNode unknown = JsonUtils.mapper().valueToTree(activity);
        for (String field : FIELDS) {
            assertThat(unknown.path("details").path("template").has(field)).as(field + " is present").isTrue();
            assertThat(unknown.path("details").path("template").path(field).isNull())
                .as(field + " is explicitly unknown").isTrue();
        }
        activity.setDetails(new Activity.Details(null, null, null, "/P",
            new Activity.Template(null, null, null, "0", "北京", "OM89"), false));
        String stored = JsonUtils.objectToJson(activity);
        var restored = JsonUtils.jsonToObject(stored, Activity.class);
        assertThat(restored.details()).isEqualTo(activity.details());
        JsonNode template = JsonUtils.mapper().readTree(stored).path("details").path("template");
        assertThat(template.path("myRig").isNull()).isTrue();
        assertThat(template.path("txPwr").asText()).isEqualTo("0");
        assertThat(template.path("myCity").asText()).isEqualTo("北京");
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void haloStorageRoundTripKeepsCandidateValuesAndOldTemplateReadable() throws Exception {
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata("activity-station"));
        activity.setSpec(new Activity.Spec("instance-a", "活动", false,
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        activity.setDetails(new Activity.Details(null, null, null, null, null, false,
            new Activity.Candidates(List.of("设备A", "设备B"), List.of("天线-01"), List.of(), List.of("10.25"),
                List.of("北京"), List.of("OM89"))));
        String stored = JsonUtils.objectToJson(activity);
        var restored = JsonUtils.jsonToObject(stored, Activity.class);
        assertThat(restored.details()).isEqualTo(activity.details());
        JsonNode candidates = JsonUtils.mapper().readTree(stored).path("details").path("candidates");
        assertThat(candidates.path("rigs").get(0).asText()).isEqualTo("设备A");
        var legacy = new Activity();
        legacy.setMetadata(RequestIdentity.metadata("legacy-activity"));
        legacy.getMetadata().setVersion(1L);
        legacy.setSpec(new Activity.Spec("instance-a", "旧活动", false, "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        legacy.setDetails(new Activity.Details(null, null, null, null,
            new Activity.Template("旧设备", null, null, null, null, null), false));
        assertThat(ActivityModels.View.from(legacy).candidates().rigs()).containsExactly("旧设备");
    }

    @Test
    @SuppressWarnings({"removal", "deprecation"})
    void defaultsSchemaAndStoragePreserveExplicitNullsAndSelectedValues() throws Exception {
        JsonNode schema = Scheme.buildFromType(Activity.class).openApiSchema();
        JsonNode activitySchema = resolve(schema, schema);
        JsonNode details = resolve(schema, activitySchema.path("properties").path("details"));
        JsonNode defaults = resolve(schema, details.path("properties").path("defaults"));
        for (String field : List.of("rigs", "antennas", "feedlines", "powers", "cities", "gridsquares")) {
            assertThat(defaults.path("properties").path(field).path("nullable").asBoolean()).as(field).isTrue();
        }
        var activity = new Activity();
        activity.setDetails(new Activity.Details(null, null, null, null, null, false,
            new Activity.Candidates(List.of("Rig A", "Rig B"), List.of(), List.of(), List.of(), List.of(), List.of()),
            new Activity.Defaults("Rig B", null, null, null, null, null)));
        String stored = JsonUtils.objectToJson(activity);
        assertThat(JsonUtils.mapper().readTree(stored).path("details").path("defaults").path("antennas").isNull()).isTrue();
        assertThat(JsonUtils.jsonToObject(stored, Activity.class).details()).isEqualTo(activity.details());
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
