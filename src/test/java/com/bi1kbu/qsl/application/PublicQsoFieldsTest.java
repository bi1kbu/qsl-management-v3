package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.qso.QsoFields;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class PublicQsoFieldsTest {
    private static final JsonMapper JSON = JsonMapper.builder()
        .changeDefaultPropertyInclusion(value -> value.withValueInclusion(JsonInclude.Include.NON_NULL))
        .build();

    @Test
    void serializedProjectionContainsOnlyThePublicFieldAllowlist() {
        var fields = JSON.readValue("""
            {
              "qsoDate":"2026-11-11","timeOn":"23:59:01",
              "stationCallsign":"BI1KBU/P","call":"JA1ABC/QRP",
              "mode":"SSB","band":"20m","freq":14.250000,"qth":"上海",
              "myCity":"PRIVATE_ONLY_CITY","myGridsquare":"PRIVATE_ONLY_MY_GRID",
              "address":"PRIVATE_ONLY_ADDRESS","gridsquare":"PRIVATE_ONLY_GRID",
              "callSubject":"PRIVATE_ONLY_SUBJECT","myRig":"PRIVATE_ONLY_MY_RIG",
              "myAntenna":"PRIVATE_ONLY_MY_ANTENNA","myFeedline":"PRIVATE_ONLY_MY_FEEDLINE",
              "txPwr":50,"rig":"PRIVATE_ONLY_RIG","antenna":"PRIVATE_ONLY_ANTENNA",
              "feedline":"PRIVATE_ONLY_FEEDLINE","rxPwr":25,
              "details":{"operator":"PRIVATE_ONLY_OPERATOR","name":"PRIVATE_ONLY_CONTACT",
                "notes":"PRIVATE_ONLY_NOTES","qthIntl":"PRIVATE_ONLY_QTH_INTL",
                "addressIntl":"PRIVATE_ONLY_ADDRESS_INTL"}
            }
            """, QsoFields.class);
        assertThat(JSON.writeValueAsString(fields)).contains("PRIVATE_ONLY");

        String encoded = JSON.writeValueAsString(PublicQsoFields.from(fields));

        assertThat(encoded).doesNotContain("PRIVATE_ONLY");
        assertThat(JSON.readTree(encoded)).isEqualTo(JSON.readTree("""
            {
              "stationCallsign":"BI1KBU/P","call":"JA1ABC/QRP","qsoDate":"2026-11-11",
              "timeOn":"23:59:01","mode":"SSB","band":"20m","freq":"14.25","qth":"上海"
            }
            """));
    }

    @Test
    void missingQthDoesNotFallBackToMailingAddressOrOtherLocations() {
        var fields = JSON.readValue("""
            {"qth":null,"address":"PRIVATE_ONLY_ADDRESS","myCity":"PRIVATE_ONLY_MY_CITY",
              "gridsquare":"PRIVATE_ONLY_GRID","details":{"qthIntl":"PRIVATE_ONLY_QTH_INTL"}}
            """, QsoFields.class);

        var projected = PublicQsoFields.from(fields);

        assertThat(projected.qth()).isNull();
        assertThat(JSON.readTree(JSON.writeValueAsString(projected)).get("qth").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"23:59", "23:59:00", "00:00:01"})
    void preservesUtcDateAndOriginalTimePrecision(String time) {
        var fields = JSON.readValue("""
            {"qsoDate":"2024-02-29","timeOn":"%s"}
            """.formatted(time), QsoFields.class);

        var projected = PublicQsoFields.from(fields);

        assertThat(projected.qsoDate()).isEqualTo("2024-02-29");
        assertThat(projected.timeOn()).isEqualTo(time);
    }

    @Test
    void unknownFieldsRemainExplicitlyNullUnderHostNonNullDefault() {
        var fields = JSON.readValue("{}", QsoFields.class);

        String encoded = JSON.writeValueAsString(PublicQsoFields.from(fields));

        assertThat(JSON.readTree(encoded)).isEqualTo(JSON.readTree("""
            {"stationCallsign":null,"call":null,"qsoDate":null,"timeOn":null,
              "mode":null,"band":null,"freq":null,"qth":null}
            """));
    }
}
