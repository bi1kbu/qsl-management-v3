package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class ReferenceTextTest {
    @Test
    void exactKeysNormalizeCaseAndWhitespaceButKeepPunctuationAndChinese() {
        assertThat(ReferenceText.key(" iCom\t IC-705\u3000")).isEqualTo("ICOMIC-705");
        assertThat(ReferenceText.key(" 自制 天线 ")).isEqualTo("自制天线");
        assertThat(ReferenceText.key("IC705")).isNotEqualTo(ReferenceText.key("IC-705"));
        assertThat(ReferenceText.id("model", "自制设备")).isEqualTo(ReferenceText.id("model", "自制设备"));
        assertThat(ReferenceText.id("model", "自制设备")).isNotEqualTo(ReferenceText.id("proposal", "自制设备"));
    }

    @Test
    void optionalPowerUsesExactWattsAndPreservesZeroAndUnknown() {
        assertThat(ReferenceText.power(null)).isNull();
        assertThat(ReferenceText.power("  ")).isNull();
        assertThat(ReferenceText.power(" 0.000 ")).isEqualTo("0");
        assertThat(ReferenceText.power("0005.2500")).isEqualTo("5.25");
        assertThat(ReferenceText.power("10000000000000000000000000000000")).isEqualTo("10000000000000000000000000000000");
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "+1", "1e3", "NaN", "0x10", "1 W", "1,000", ".5", "5.", "100000000000000000000000000000000"})
    void invalidOrExcessivePowerIsRejected(String value) {
        assertThatThrownBy(() -> ReferenceText.power(value)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void candidateValidationKeepsTextOriginalAndUsesFieldSpecificRules() {
        assertThat(ReferenceText.candidate(SharedProfile.Field.QTH, " 北京 海淀 ")).isEqualTo("北京 海淀");
        assertThat(ReferenceText.candidate(SharedProfile.Field.POWER, "5.000")).isEqualTo("5");
        assertThat(ReferenceText.candidate(SharedProfile.Field.GRID, "om89")).isEqualTo("om89");
        assertThatThrownBy(() -> ReferenceText.candidate(SharedProfile.Field.QTH, " "))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> ReferenceText.candidate(SharedProfile.Field.RIG, "设".repeat(501)))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> ReferenceText.candidate(SharedProfile.Field.GRID, "ZZ99"))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void emailRejectsWhitespaceAndIncompleteIdentity() {
        assertThat(ReferenceText.email(null)).isNull();
        assertThat(ReferenceText.email(" user@example.test ")).isEqualTo("user@example.test");
        for (String value : new String[] {"user", "user@", "@example.test", "user name@example.test", "user@@example.test",
            "user\u3000name@example.test", "user@example\u00a0.test"}) {
            assertThatThrownBy(() -> ReferenceText.email(value)).isInstanceOf(ResponseStatusException.class);
        }
    }
}
