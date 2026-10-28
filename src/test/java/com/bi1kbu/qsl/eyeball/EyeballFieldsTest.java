package com.bi1kbu.qsl.eyeball;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class EyeballFieldsTest {
    @Test
    void normalizesCallsignsAndTextWithoutChangingUtcPrecision() {
        var value = EyeballFields.validate(new EyeballFields(" bi1kbu/p ", " ja1abc/1 ",
            " 2024-02-29 ", " 23:59:00 ", " 中文地点 ", " 中文留言 "));
        assertThat(value).isEqualTo(new EyeballFields("BI1KBU/P", "JA1ABC/1", "2024-02-29",
            "23:59:00", "中文地点", "中文留言"));
        assertThat(EyeballFields.validate(new EyeballFields("a", "b", "0001-01-01", "00:00", " ", null)))
            .isEqualTo(new EyeballFields("A", "B", "0001-01-01", "00:00", null, null));
        assertThat(EyeballFields.validate(new EyeballFields("a", "b", "9999-12-31", "23:59:59", null, null))
            .exchangeDate()).isEqualTo("9999-12-31");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "2026-02-29", "2024-02-30", "2026-1-01", "2026/01/01",
        "2026-10-26T00:00:00Z", "0000-01-01", "10000-01-01"})
    void requiresRealCivilDateWithFourDigitYear(String date) {
        invalid(() -> EyeballFields.validate(new EyeballFields("A", "B", date, "12:34", null, null)));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "24:00", "23:60", "23:59:60", "1:01", "12:3", "1234", "12:34Z",
        "12:34:00.0", "12:34+08:00"})
    void requiresStrictUtcMinuteOrSecondTime(String time) {
        invalid(() -> EyeballFields.validate(new EyeballFields("A", "B", "2026-10-26", time, null, null)));
    }

    @Test
    void requiresBothCallsignsAndRejectsOverlongText() {
        invalid(() -> EyeballFields.validate(null));
        invalid(() -> EyeballFields.validate(new EyeballFields(null, "B", "2026-10-26", "12:34", null, null)));
        invalid(() -> EyeballFields.validate(new EyeballFields("A", " ", "2026-10-26", "12:34", null, null)));
        invalid(() -> EyeballFields.validate(new EyeballFields("A".repeat(65), "B", "2026-10-26", "12:34", null, null)));
        invalid(() -> EyeballFields.validate(new EyeballFields("A", "B", "2026-10-26", "12:34", "地".repeat(501), null)));
        invalid(() -> EyeballFields.validate(new EyeballFields("A", "B", "2026-10-26", "12:34", null, "言".repeat(2001))));
        assertThat(EyeballFields.validate(new EyeballFields("A".repeat(64), "B", "2026-10-26", "12:34",
            "地".repeat(500), "言".repeat(2000))).message()).hasSize(2000);
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
