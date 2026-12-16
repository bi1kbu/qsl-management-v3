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

    @ParameterizedTest @ValueSource(strings = {"2.0.0", "3.0.47", "2.999999999.999999999"})
    void onlyExactReleaseVersionsAreCaptured(String version) {
        assertThat(TelemetryModels.validPluginVersion(version)).isTrue();
    }

    @ParameterizedTest @ValueSource(strings = {"1.0.0", "4.0.0", "02.0.1", "3.01.0", "2.0.00", "3.0.1000000000", "3.0.1-rc", " 3.0.1", "3a0a1"})
    void malformedVersionsCannotBecomeReports(String version) {
        assertThat(TelemetryModels.validPluginVersion(version)).isFalse();
    }

    @Test void absentRemoteConsentRemainsUnknownRatherThanFabricatingAnExcludedExit() {
        var remote = json.readValue("{\"siteId\":\"site\",\"registrationId\":\"registration\",\"revision\":1,\"siteUrl\":\"https://site.example\"}",
            TelemetryModels.RemoteStatus.class);
        assertThat(remote.enabled()).isNull(); assertThat(remote.included()).isNull();
    }
}
