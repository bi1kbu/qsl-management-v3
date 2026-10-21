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

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) { return definition; }
        String reference = definition.path("$ref").asText();
        assertThat(reference).startsWith("#/components/schemas/");
        JsonNode resolved = schema.at(reference.substring(1));
        assertThat(resolved.isMissingNode()).as(reference + " resolves").isFalse();
        return resolved;
    }
}
