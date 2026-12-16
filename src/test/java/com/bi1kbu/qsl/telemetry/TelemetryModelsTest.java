package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class TelemetryModelsTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @ParameterizedTest @ValueSource(strings = {"\"true\"", "1", "0", "[]", "{}"})
    void consentCannotBeCoercedFromNonBooleanJson(String value) {
        assertThatThrownBy(() -> json.readValue("{\"version\":1,\"enabled\":" + value + ",\"included\":true}",
            TelemetryModels.ParticipationInput.class)).isInstanceOf(RuntimeException.class);
    }

    @Test void absentRemoteConsentRemainsUnknownRatherThanFabricatingAnExcludedExit() {
        var remote = json.readValue("{\"siteId\":\"site\",\"registrationId\":\"registration\",\"revision\":1,\"siteUrl\":\"https://site.example\"}",
            TelemetryModels.RemoteStatus.class);
        assertThat(remote.enabled()).isNull(); assertThat(remote.included()).isNull();
    }
}
