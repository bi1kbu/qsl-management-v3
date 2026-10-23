package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

class QsoSerializationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void ordinaryQsoWithoutRetainedSourcesSurvivesJacksonRoundTrip() throws Exception {
        var qso = new Qso();
        qso.setSpec(new Qso.Spec("callsign-a", "activity-a", null,
            "alice", null, "alice", null));

        String encoded = JSON.writeValueAsString(qso);
        Qso decoded = JSON.readValue(encoded, Qso.class);

        assertThat(decoded.getRetainedValues()).isNull();
        assertThat(decoded.getSpec().callsignId()).isEqualTo("callsign-a");
    }
}
