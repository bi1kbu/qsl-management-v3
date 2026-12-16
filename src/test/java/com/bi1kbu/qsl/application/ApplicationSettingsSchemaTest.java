package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

class ApplicationSettingsSchemaTest {
    @Test
    void historicalSettingsAndExplicitAutomaticPoliciesRoundTripWithTheHaloSchema() {
        var old = new ApplicationSettings();
        old.setMetadata(RequestIdentity.metadata("settings-a"));
        old.setSpec(new ApplicationSettings.Spec("a", true, true, 2, "owner", Instant.EPOCH, false));
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(old), ApplicationSettings.class);
        assertThat(restored.reviewMode(CardApplication.Kind.EYEBALL)).isEqualTo(ApplicationSettings.ReviewMode.MANUAL);
        assertThat(restored.reviewMode(CardApplication.Kind.QSL)).isEqualTo(ApplicationSettings.ReviewMode.MANUAL);
        assertThat(restored.cooldownMinutes()).isEqualTo(5);
        assertThat(restored.notifyStationOnAutoApproval()).isFalse();

        old.setEyeballReviewMode(ApplicationSettings.ReviewMode.AUTO_APPROVE);
        old.setQslReviewMode(ApplicationSettings.ReviewMode.MANUAL);
        old.setCooldownMinutes(0);
        old.setNotifyStationOnAutoApproval(true);
        restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(old), ApplicationSettings.class);
        assertThat(restored.getEyeballReviewMode()).isEqualTo(ApplicationSettings.ReviewMode.AUTO_APPROVE);
        assertThat(restored.getQslReviewMode()).isEqualTo(ApplicationSettings.ReviewMode.MANUAL);
        assertThat(restored.cooldownMinutes()).isZero();
        assertThat(restored.notifyStationOnAutoApproval()).isTrue();

        JsonNode schema = Scheme.buildFromType(ApplicationSettings.class).openApiSchema();
        var properties = resolve(schema, schema).path("properties");
        for (String field : List.of("eyeballReviewMode", "qslReviewMode", "cooldownMinutes", "notifyStationOnAutoApproval")) {
            assertThat(properties.path(field).path("nullable").asBoolean()).as(field).isTrue();
        }
        assertThat(resolve(schema, properties.path("eyeballReviewMode")).path("enum").toString())
            .contains("MANUAL", "AUTO_APPROVE");
    }

    private static JsonNode resolve(JsonNode schema, JsonNode value) {
        return value.has("$ref") ? resolve(schema, schema.at(value.path("$ref").asText().substring(1))) : value;
    }
}
