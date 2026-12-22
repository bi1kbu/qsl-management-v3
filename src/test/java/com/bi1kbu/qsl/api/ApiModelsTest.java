package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.callsign.CallsignProfile;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class ApiModelsTest {
    @Test
    void profileReadKeepsBothOptionalContactGroupsExplicitWithoutFallingBack() throws Exception {
        var profile = JsonUtils.jsonToObject("""
            {"addressLine2":"原中文地址","recipient":"收件人","email":"zh@example.invalid"}
            """, CallsignProfile.class);
        var json = JsonUtils.mapper().readTree(JsonUtils.objectToJson(profile));

        assertThat(json.get("addressLine2").asText()).isEqualTo("原中文地址");
        for (String field : List.of("addressLine1", "addressLine1En", "addressLine2En", "recipientEn", "postalCodeEn", "countryEn", "phoneEn", "emailEn")) {
            assertThat(json.has(field)).as(field + " is explicitly present").isTrue();
            assertThat(json.get(field).isNull()).as(field + " stays unknown").isTrue();
        }
        assertThat(profile.email()).isEqualTo("zh@example.invalid");
        assertThat(profile.emailEn()).isNull();
    }

    @Test
    void unknownQsoValuesRemainExplicitNullWithHaloMapper() throws Exception {
        var view = new ApiModels.QsoView("qso-a", "instance-a", "default-a", "2026-10-17",
            "12:34", "BI1KBU", "BG4ABC", "SSB", "20m", null, "北京", null,
            null, "通信地址", null, "alice", Instant.parse("2026-10-17T12:34:00Z"),
            1L, "alice", Instant.parse("2026-10-17T12:34:00Z"), false,
            null, null, null, null, null, null, null, null, null, false, List.of(), null, null, false, false, false, null, null);

        var json = JsonUtils.mapper().readTree(JsonUtils.objectToJson(view));

        for (String field : new String[] {"freq", "myGridsquare", "qth", "gridsquare", "callSubject",
            "myRig", "myAntenna", "myFeedline", "txPwr", "rig", "antenna", "feedline", "rxPwr",
            "contactProfileId", "activityName", "importOrigin"}) {
            assertThat(json.has(field)).as("response contains %s", field).isTrue();
            assertThat(json.get(field).isNull()).as("unknown %s is null", field).isTrue();
        }
        assertThat(json.get("address").asText()).isEqualTo("通信地址");
    }
}
