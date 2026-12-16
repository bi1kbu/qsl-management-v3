package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class ApplicationStationNotificationSchemaTest {
    @ParameterizedTest
    @EnumSource(ApplicationStationNotification.State.class)
    void noticePersistsAllOutcomesAndUnknownIsOnlyADetailProjection(ApplicationStationNotification.State state) {
        var application = new CardApplication();
        var notice = new ApplicationStationNotification("approval-event", null, Instant.parse("2026-12-07T10:00:00Z"),
            state, null, null, null);
        application.setStationNotification(notice);
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(application), CardApplication.class);
        assertThat(restored.getStationNotification()).isEqualTo(notice);
        var view = ApplicationReadModels.StationNotification.from(restored.getStationNotification());
        assertThat(view.state()).isEqualTo(switch (state) {
            case WAITING_BUSINESS -> "NOT_STARTED";
            case STARTED -> "UNKNOWN";
            default -> state.name();
        });
        assertThat(JsonUtils.objectToJson(view)).doesNotContain("eventId", "approval-event");
    }

    @Test
    void oldApplicationsRetainMissingNoticeAndHaloSchemaAcceptsNullableSnapshotFields() {
        assertThat(JsonUtils.jsonToObject("{}", CardApplication.class).getStationNotification()).isNull();
        JsonNode schema = Scheme.buildFromType(CardApplication.class).openApiSchema();
        var property = resolve(schema, schema).path("properties").path("stationNotification");
        assertThat(resolve(schema, property).path("nullable").asBoolean()).isTrue();
        var fields = resolve(schema, property).path("properties");
        for (String name : java.util.List.of("recipientEmail", "startedAt", "finishedAt", "failure")) {
            assertThat(fields.path(name).path("nullable").asBoolean()).as(name).isTrue();
        }
    }

    private static JsonNode resolve(JsonNode schema, JsonNode node) {
        return node.has("$ref") ? schema.at(node.path("$ref").asText().substring(1)) : node;
    }
}
