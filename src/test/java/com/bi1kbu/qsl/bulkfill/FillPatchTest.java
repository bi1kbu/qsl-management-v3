package com.bi1kbu.qsl.bulkfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class FillPatchTest {
    @Test
    void acceptsPartialFactsAndPreservesUnknownFields() {
        var patch = FillPatch.parse(Map.of("myCity", " 北京 ", "details", Map.of("qthIntl", "Tokyo")));

        assertThat(patch.myCity()).isEqualTo("北京");
        assertThat(patch.call()).isNull();
        assertThat(patch.details().qthIntl()).isEqualTo("Tokyo");
        assertThat(patch.details().comment()).isNull();
    }

    @Test
    void rejectsMetadataAndEmptyOrNonTextValues() {
        assertBad(Map.of("activityId", "other"));
        assertBad(Map.of("details", Map.of("sourceRecordId", "abc")));
        assertBad(Map.of("freq", 14.074));
        assertBad(Map.of("myCity", "   "));
    }

    @Test
    void validatesIndividualValuesAndAllowsSubjectWithoutPatchingCall() {
        assertBad(Map.of("freq", "-1"));
        assertBad(Map.of("details", Map.of("cqz", "99")));
        var patch = FillPatch.parse(Map.of("callSubject", "JA1ABC"));
        assertThat(patch.call()).isNull();
        assertThat(patch.callSubject()).isEqualTo("JA1ABC");
    }

    private static void assertBad(Map<String, Object> fields) {
        assertThatThrownBy(() -> FillPatch.parse(fields))
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
}
