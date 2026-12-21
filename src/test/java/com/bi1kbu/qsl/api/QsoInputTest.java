package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.qso.QsoFieldMerge;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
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
import run.halo.app.infra.utils.JsonUtils;

class QsoInputTest {
    @Test
    void preservesBothStationsEquipmentAndExactPowerIncludingZero() {
        var fields = QsoInput.validate(equipment(Map.of("callSubject", " bg4abc ",
            "myRig", " 自制设备 ", "myAntenna", "倒V", "myFeedline", "馈线甲", "txPwr", "5.000",
            "rig", "设备乙", "antenna", "八木", "feedline", "馈线乙", "rxPwr", "0.00")));
        assertThat(fields.call()).isEqualTo("BG4ABC");
        assertThat(fields.callSubject()).isEqualTo("BG4ABC");
        assertThat(fields.myRig()).isEqualTo("自制设备");
        assertThat(fields.myAntenna()).isEqualTo("倒V");
        assertThat(fields.myFeedline()).isEqualTo("馈线甲");
        assertThat(fields.rig()).isEqualTo("设备乙");
        assertThat(fields.antenna()).isEqualTo("八木");
        assertThat(fields.feedline()).isEqualTo("馈线乙");
        assertThat(fields.txPwr()).isEqualTo(new BigDecimal("5"));
        assertThat(fields.rxPwr()).isEqualTo(BigDecimal.ZERO);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"H", "M", "L"})
    void levelsSurviveHistoricalEditingAndMergeWithoutInventingWatts(String level) {
        var atLevel = QsoInput.validate(equipment(Map.of("txPwr", level.toLowerCase(java.util.Locale.ROOT),
            "rxPwr", level)));
        assertThat(atLevel.txPwr()).isNull();
        assertThat(atLevel.rxPwr()).isNull();
        assertThat(atLevel.txPowerText()).isEqualTo(level);
        assertThat(atLevel.rxPowerText()).isEqualTo(level);
        assertThat(QsoInput.validateHistorical(QsoInput.from(atLevel))).isEqualTo(atLevel);
        var watts = QsoInput.validate(equipment(Map.of("txPwr", "5", "rxPwr", "0")));
        var conflicts = QsoFieldMerge.preview(atLevel, watts);
        assertThat(conflicts.differences()).extracting(QsoFieldMerge.Diff::field)
            .containsExactlyInAnyOrder("txPwr", "rxPwr");
        var selected = QsoFieldMerge.resolve(atLevel, watts, Map.of(
            "txPwr", QsoFieldMerge.Choice.EXISTING, "rxPwr", QsoFieldMerge.Choice.INCOMING));
        assertThat(selected.txPowerText()).isEqualTo(level);
        assertThat(selected.rxPwr()).isEqualByComparingTo("0");
        assertThat(selected.rxLevel()).isNull();
        assertThat(QsoFieldMerge.fillEmpty(atLevel, watts)).isEqualTo(atLevel);
    }

    @Test
    void missingEquipmentAndHistoricalProfileIdentityRemainUnknown() {
        var fields = QsoInput.validate(equipment(Map.of("call", "JA1/BG4ABC/P", "myRig", " ", "rxPwr", " ")));
        assertThat(fields.callSubject()).isNull();
        assertThat(fields.myRig()).isNull();
        assertThat(fields.rig()).isNull();
        assertThat(fields.txPwr()).isNull();
        assertThat(fields.rxPwr()).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"myRig", "myAntenna", "myFeedline", "rig", "antenna", "feedline"})
    void boundsEachEquipmentTextField(String field) {
        assertThat(QsoInput.validate(equipment(Map.of(field, "设".repeat(500))))).isNotNull();
        assertThatThrownBy(() -> QsoInput.validate(equipment(Map.of(field, "设".repeat(501)))))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("超过 500");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"HH", "HIGH", "H W", "X", "-1", "+1", "1e2", "NaN", "1 W", ".5", "1.", "1,000", "123456789012345678901234567890123"})
    void rejectsInvalidOrUnboundedPowerForEitherStation(String value) {
        for (String field : new String[] {"txPwr", "rxPwr"}) {
            assertThatThrownBy(() -> QsoInput.validate(equipment(Map.of(field, value))))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("功率");
        }
    }

    private static ApiModels.CreateQso equipment(Map<String, String> values) {
        var fields = new LinkedHashMap<String, String>();
        fields.put("qsoDate", "2026-10-20");
        fields.put("timeOn", "12:34");
        fields.put("stationCallsign", "BI1KBU/P");
        fields.put("call", "BG4ABC");
        fields.put("mode", "SSB");
        fields.put("band", "20m");
        fields.put("myCity", "北京");
        fields.put("qth", "上海");
        fields.putAll(values);
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(fields), ApiModels.CreateQso.class);
    }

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
            fields.qth(), fields.address(), fields.gridsquare(),
            fields.callSubject(), fields.myRig(), fields.myAntenna(), fields.myFeedline(), fields.txPwr(),
            fields.rig(), fields.antenna(), fields.feedline(), fields.rxPwr());
        assertThatThrownBy(() -> QsoInput.validate(edit))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining(message);
    }

    @Test
    void manualEditCanClearOptionalFieldsWithoutReplacingThemFromOtherSources() {
        var actual = QsoInput.validate(new ApiModels.EditQso(1L, "2026-10-18", "00:00",
            "BI1KBU/P", "BG4ABC", "SSB", "20m", " ", "北京", "", "", "通信地址", "",
            null, null, null, null, null, null, null, null, null));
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
            "BG4ABC", "USB", "20m", null, "北京", null, "上海", null, null,
            null, null, null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> QsoInput.validate(invalid)).hasMessageContaining("正式 MODE");
    }

    @Test
    void historicalValidationPreservesCompletelyUnknownAndPartialFacts() {
        var empty = QsoInput.validateHistorical(historical(Map.of()));
        assertThat(empty.qsoDate()).isNull();
        assertThat(empty.timeOn()).isNull();
        assertThat(empty.stationCallsign()).isNull();
        assertThat(empty.call()).isNull();
        assertThat(empty.mode()).isNull();
        assertThat(empty.band()).isNull();
        assertThat(empty.freq()).isNull();
        assertThat(empty.myCity()).isNull();
        assertThat(empty.qth()).isNull();

        var onlyDate = QsoInput.validateHistorical(historical(Map.of("qsoDate", "1982-03-04")));
        assertThat(onlyDate.qsoDate()).isEqualTo(java.time.LocalDate.parse("1982-03-04"));
        assertThat(onlyDate.timeOn()).isNull();

        var onlyEnd = QsoInput.validateHistorical(historical(Map.of("details", Map.of(
            "qsoDateOff", "1982-03-05", "timeOff", "00:02"))));
        assertThat(onlyEnd.qsoDate()).isNull();
        assertThat(onlyEnd.timeOn()).isNull();
        assertThat(onlyEnd.details().qsoDateOff()).isEqualTo(java.time.LocalDate.parse("1982-03-05"));
        assertThat(onlyEnd.details().timeOff()).isEqualTo("00:02");

        var dateOnlyWithUncomparableEndTime = QsoInput.validateHistorical(historical(Map.of(
            "qsoDate", "1982-03-04", "details", Map.of("qsoDateOff", "1982-03-04", "timeOff", "00:02"))));
        assertThat(dateOnlyWithUncomparableEndTime.details().timeOff()).isEqualTo("00:02");
        assertThatThrownBy(() -> QsoInput.validateHistorical(historical(Map.of(
            "qsoDate", "1982-03-04", "details", Map.of("qsoDateOff", "1982-03-03")))))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("结束日期不能早于开始日期");
    }

    @Test
    void historicalValidationAllowsImportOnlyModesAndValidSubmodeWithoutInventingMode() {
        var oldMode = QsoInput.validateHistorical(historical(Map.of("mode", "c4fm")));
        assertThat(oldMode.mode()).isEqualTo("C4FM");

        var submodeOnly = QsoInput.validateHistorical(historical(Map.of("details", Map.of("submode", "USB"))));
        assertThat(submodeOnly.mode()).isNull();
        assertThat(submodeOnly.details().submode()).isEqualTo("USB");

        assertThatThrownBy(() -> QsoInput.validateHistorical(
            historical(Map.of("details", Map.of("submode", "not-a-submode")))))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("子模式");
    }

    @Test
    void historicalValidationStillValidatesPopulatedValuesAndProfileSubject() {
        for (Map<String, ?> values : List.of(
            Map.of("qsoDate", "2026-02-29"),
            Map.of("timeOn", "24:00"),
            Map.of("mode", "USB"),
            Map.of("band", "unknown-band"),
            Map.of("freq", "NaN"),
            Map.of("myGridsquare", "ZZ99"),
            Map.of("details", Map.of("cqz", "99")),
            Map.of("call", "JA1/BG4ABC/P", "callSubject", "OTHER1")
        )) {
            assertThatThrownBy(() -> QsoInput.validateHistorical(historical(values)))
                .isInstanceOf(ResponseStatusException.class);
        }
        assertThatThrownBy(() -> QsoInput.validateHistorical(historical(Map.of("callSubject", "BG4ABC"))))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("完整呼号");

        var noSubject = QsoInput.validateHistorical(historical(Map.of("call", "BG4ABC")));
        assertThat(noSubject.callSubject()).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {
        "C4FM,c4fm,C4FM", "C4FM, c4Fm ,C4FM", "<null>,C4FM,REJECT", "FT8,C4FM,REJECT",
        "C4FM,DSTAR,REJECT", "C4FM,CW,CW", "C4FM,<null>,<null>", "C4FM,NOT_A_MODE,REJECT"
    }, nullValues = "<null>")
    void editOnlyPreservesExistingImportOnlyModeAndRequiresOfficialReplacement(String previousMode,
                                                                                String nextMode,
                                                                                String expected) {
        assertThat(com.bi1kbu.qsl.qso.AdifValues.isImportOnlyMode("C4FM")).isTrue();
        assertThat(com.bi1kbu.qsl.qso.AdifValues.isImportOnlyMode("DSTAR")).isTrue();
        var previous = QsoInput.validateHistorical(historical(previousMode == null ? Map.of() : Map.of("mode", previousMode)));
        var input = historical(nextMode == null ? Map.of() : Map.of("mode", nextMode));
        if ("REJECT".equals(expected)) {
            assertThatThrownBy(() -> QsoInput.validateEdit(input, previous))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                    assertThat(error.getStatusCode().value()).isEqualTo(400));
        } else {
            var edited = QsoInput.validateEdit(input, previous);
            assertThat(edited.mode()).isEqualTo(expected);
            QsoInput.requireIncompleteConfirmation(edited, true);
            assertThat(previous.mode()).isEqualTo(previousMode);
        }
    }

    @Test
    void normalValidationStillRequiresNewEntryFields() {
        assertThatThrownBy(() -> QsoInput.validate(historical(Map.of())))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("通联日期不能为空");
    }

    @Test
    void missingRequiredFieldsListsOnlyTheNormalMinimumAndConfirmationPreservesUnknowns() {
        var empty = QsoInput.validateHistorical(historical(Map.of()));
        assertThat(QsoInput.missingRequiredFields(empty)).containsExactly("通联日期", "开始时间",
            "我方实际呼号", "对方呼号", "模式", "波段和频率（至少一项）", "我方地点和网格（至少一项）",
            "对方通联地点、通信地址和网格（至少一项）");
        assertThatCode(() -> QsoInput.requireIncompleteConfirmation(empty, true)).doesNotThrowAnyException();
        assertThat(empty.qsoDate()).isNull();
        assertThat(empty.call()).isNull();
        assertThat(empty.txPwr()).isNull();
        assertThat(empty.details()).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(booleans = false)
    void missingRequiredFieldsRequireExplicitTrueForConfirmation(Boolean confirmed) {
        var fields = QsoInput.validateHistorical(historical(Map.of("qsoDate", "1982-03-04")));
        assertThatThrownBy(() -> QsoInput.requireIncompleteConfirmation(fields, confirmed))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(400);
                assertThat(error.getReason()).contains("再次确认", "开始时间", "我方实际呼号", "对方呼号", "模式")
                    .doesNotContain("通联日期");
            });
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"myCity,qth", "myGridsquare,address", "myCity,gridsquare",
        "myCityIntl,qthIntl", "myCityIntl,addressIntl"})
    void completenessAcceptsEachExistingLocationAlternativeIncludingInternationalFields(String own, String contact) {
        var values = new LinkedHashMap<String, Object>();
        values.put("qsoDate", "2026-10-20");
        values.put("timeOn", "12:34");
        values.put("stationCallsign", "BI1KBU/P");
        values.put("call", "BG4ABC");
        values.put("mode", "SSB");
        values.put("freq", "14.1");
        var details = new LinkedHashMap<String, String>();
        for (String field : List.of(own, contact)) {
            String location = field.toLowerCase().contains("grid") ? "OM89" : "已知位置";
            if (field.endsWith("Intl")) { details.put(field, location); }
            else { values.put(field, location); }
        }
        if (!details.isEmpty()) { values.put("details", details); }
        var fields = QsoInput.validate(historical(values));
        assertThat(QsoInput.missingRequiredFields(fields)).isEmpty();
        assertThatCode(() -> QsoInput.requireIncompleteConfirmation(fields, null)).doesNotThrowAnyException();
        assertThatCode(() -> QsoInput.requireIncompleteConfirmation(fields, false)).doesNotThrowAnyException();
        assertThat(fields.band()).isNull();
        assertThat(fields.txPwr()).isNull();
    }

    private static ApiModels.CreateQso entry(String date, String time, String band, String freq,
                                   String myCity, String myGrid, String qth, String address,
                                   String grid) {
        return new ApiModels.CreateQso("irrelevant-for-field-validation", date, time, "BI1KBU/P", "BG4ABC", "SSB", band, freq,
            myCity, myGrid, qth, address, grid,
            null, null, null, null, null, null, null, null, null, null);
    }

    private static ApiModels.CreateQso historical(Map<String, ?> values) {
        return JsonUtils.jsonToObject(JsonUtils.objectToJson(values), ApiModels.CreateQso.class);
    }

    private static ApiModels.EditQso decodeEdit(String json) {
        var buffer = DefaultDataBufferFactory.sharedInstance.wrap(json.getBytes(StandardCharsets.UTF_8));
        return (ApiModels.EditQso) new JacksonJsonDecoder().decode(buffer,
            ResolvableType.forClass(ApiModels.EditQso.class), MediaType.APPLICATION_JSON, Map.of());
    }
}
