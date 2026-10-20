package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.core.ResolvableType;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.web.server.ResponseStatusException;

class QsoInputTest {
    @Test
    void editVersionUsesExactJsonIntegerTokens() {
        assertThat(decodeEdit("{\"version\":123}").version()).isEqualTo(123L);
        assertThat(decodeEdit("{}").version()).isNull();
        for (String token : new String[] {"1.0", "1e2", "\"1\"", "true", "9223372036854775808"}) {
            assertThatThrownBy(() -> decodeEdit("{\"version\":" + token + "}"))
                .isInstanceOf(DecodingException.class);
        }
    }

    @Test
    void acceptsBandOnlyWithoutInventingFrequencyAndKeepsPostalAddressSeparate() {
        var actual = QsoInput.validate(entry("2026-10-17", "12:34", "20m", null,
            "北京", null, null, "上海市某通信地址", null));
        assertThat(actual.freq()).isNull();
        assertThat(actual.qth()).isNull();
        assertThat(actual.address()).isEqualTo("上海市某通信地址");
        assertThat(actual.myGridsquare()).isNull();
    }

    @Test
    void preservesBothKnownFieldsAndExactDecimalValue() {
        var actual = QsoInput.validate(entry("2024-02-29", "23:59:59", "20m", "14.074000",
            "北京", "OM89", "上海", "通信地址", "PM01"));
        assertThat(actual.band()).isEqualTo("20m");
        assertThat(actual.freq()).isEqualTo(new java.math.BigDecimal("14.074"));
        assertThat(actual.timeOn()).isEqualTo("23:59:59");
        assertThat(actual.qth()).isEqualTo("上海");
        assertThat(actual.address()).isEqualTo("通信地址");
    }

    @ParameterizedTest
    @MethodSource("invalidEntries")
    void rejectsInvalidOrIncompleteNewEntries(ApiModels.CreateQso fields, String message) {
        assertThatThrownBy(() -> QsoInput.validate(fields))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining(message);
        var edit = new ApiModels.EditQso(1L, fields.qsoDate(), fields.timeOn(), fields.stationCallsign(),
            fields.call(), fields.mode(), fields.band(), fields.freq(), fields.myCity(), fields.myGridsquare(),
            fields.qth(), fields.address(), fields.gridsquare());
        assertThatThrownBy(() -> QsoInput.validate(edit))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining(message);
    }

    @Test
    void manualEditCanClearOptionalFieldsWithoutReplacingThemFromOtherSources() {
        var actual = QsoInput.validate(new ApiModels.EditQso(1L, "2026-10-18", "00:00",
            "BI1KBU/P", "BG4ABC", "SSB", "20m", " ", "北京", "", "", "通信地址", ""));
        assertThat(actual.freq()).isNull();
        assertThat(actual.myGridsquare()).isNull();
        assertThat(actual.qth()).isNull();
        assertThat(actual.gridsquare()).isNull();
        assertThat(actual.address()).isEqualTo("通信地址");
        assertThat(actual.timeOn()).isEqualTo("00:00");
    }

    static Stream<Arguments> invalidEntries() {
        return Stream.of(
            Arguments.of(entry("2026-02-29", "12:34", "20m", null,
                "北京", null, "上海", null, null), "日期"),
            Arguments.of(entry("2026-10-17", "24:00", "20m", null,
                "北京", null, "上海", null, null), "时间"),
            Arguments.of(entry("2026-10-17", "12:34", null, null,
                "北京", null, "上海", null, null), "波段和频率"),
            Arguments.of(entry("2026-10-17", "12:34", "20m", "0",
                "北京", null, "上海", null, null), "频率须"),
            Arguments.of(entry("2026-10-17", "12:34", "20m", "NaN",
                "北京", null, "上海", null, null), "频率须"),
            Arguments.of(entry("2026-10-17", "12:34", "20m", null,
                " ", null, "上海", null, null), "我方地点和网格"),
            Arguments.of(entry("2026-10-17", "12:34", "20m", null,
                "北京", null, null, " ", null), "对方通联地点"),
            Arguments.of(entry("2026-10-17", "12:34", "bogus", null,
                "北京", null, "上海", null, null), "波段须"),
            Arguments.of(entry("2026-10-17", "12:34", "20m", null,
                "北京", "ZZ99", "上海", null, null), "Maidenhead"),
            Arguments.of(entry("2026-10-17", "12:34", "20m", null,
                "北京", "OM89", "上海", null, "PM01YY"), "Maidenhead"));
    }

    @Test
    void rejectsModeThatIsOnlyAnImportAliasOrSubmode() {
        var invalid = new ApiModels.CreateQso("irrelevant", "2026-10-17", "12:34", "BI1KBU",
            "BG4ABC", "USB", "20m", null, "北京", null, "上海", null, null);
        assertThatThrownBy(() -> QsoInput.validate(invalid)).hasMessageContaining("正式 MODE");
    }

    private static ApiModels.CreateQso entry(String date, String time, String band, String freq,
                                   String myCity, String myGrid, String qth, String address,
                                   String grid) {
        return new ApiModels.CreateQso("irrelevant-for-field-validation", date, time, "BI1KBU/P", "BG4ABC", "SSB", band, freq,
            myCity, myGrid, qth, address, grid);
    }

    private static ApiModels.EditQso decodeEdit(String json) {
        var buffer = DefaultDataBufferFactory.sharedInstance.wrap(json.getBytes(StandardCharsets.UTF_8));
        return (ApiModels.EditQso) new JacksonJsonDecoder().decode(buffer,
            ResolvableType.forClass(ApiModels.EditQso.class), MediaType.APPLICATION_JSON, Map.of());
    }
}
