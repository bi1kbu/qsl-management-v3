package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.QsoInput;
import org.junit.jupiter.api.Test;
import run.halo.app.infra.utils.JsonUtils;

class QsoSnapshotFieldsTest {
    @Test
    void completeFactsRoundTripKeepsUnicodePrecisionAndIndependentSources() {
        var fields = fields("中文原文");
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(fields), QsoFields.class);
        assertThat(restored).isEqualTo(fields);
        assertThat(restored.details().srx().toString()).isEqualTo("9007199254740993");
        assertThat(restored.details().comment()).isEqualTo("中文原文");
        assertThat(restored.details().commentIntl()).isEqualTo("独立来源");
        assertThat(QsoDetails.Input.from(restored.details()).antennaLength()).isEqualTo("10.000000000000001");
    }

    @Test
    void clearingAnExtendedFieldChangesDigestAndAuditsTheRemovedValue() {
        var original = fields("中文原文");
        var cleared = fields("");
        assertThat(QsoChanges.creationDigest(cleared)).isNotEqualTo(QsoChanges.creationDigest(original));
        assertThat(QsoChanges.between(original, cleared)).singleElement().satisfies(change -> {
            assertThat(change.field()).isEqualTo("comment");
            assertThat(change.before()).isEqualTo("中文原文");
            assertThat(change.after()).isNull();
        });
    }

    private static QsoFields fields(String comment) {
        var input = JsonUtils.jsonToObject("""
            {"qsoDate":"2026-10-22","timeOn":"12:34","stationCallsign":"BI1KBU/P",
             "call":"BG4ABC","mode":"SSB","band":"20m","myCity":"北京","qth":"上海",
             "details":{"srx":"9007199254740993","comment":"%s","commentIntl":"独立来源",
                        "antennaLength":"10.000000000000001"}}
            """.formatted(comment), ApiModels.CreateQso.class);
        return QsoInput.validate(input);
    }
}
