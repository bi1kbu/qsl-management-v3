package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.migration.V2QsoConversion.InvalidConversion;
import com.bi1kbu.qsl.migration.V2QsoConversion.Target;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;
import run.halo.app.extension.Scheme;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2QsoConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Target TARGET = new Target("target-qso", "instance", "default-activity", null);

    @Test
    void convertsCompleteSourceWithoutInventingIdentityOrChangingSource() {
        var source = source(Map.ofEntries(
            Map.entry("sceneType", "QSO"), Map.entry("date", "2026-01-01"), Map.entry("time", "0030"),
            Map.entry("timezone", "UTC+8"), Map.entry("freq", "14.0740"), Map.entry("myRigMode", "FT8"),
            Map.entry("myRig", " 我方设备原文 "), Map.entry("myRigAnt", "天线原文"), Map.entry("myRigPwr", "50 W"),
            Map.entry("myQth", " 我方地点 "), Map.entry("operator", " bg0tst/p "), Map.entry("callSign", " bg0xyz "),
            Map.entry("rig", "对方设备"), Map.entry("ant", "对方天线"), Map.entry("pwr", "0.5瓦"),
            Map.entry("qth", "对方地点"), Map.entry("rstSent", "-12"), Map.entry("rstRcvd", "-06"),
            Map.entry("remarks", " 原备注\nCOMMENT: 原文；NOTES: 仍是原文 \n")));
        map(source, "metadata").put("creationTimestamp", "2026-01-02T03:04:05+08:00");
        source.getData().put("status", Map.of("autoCreated", true, "source", "旧来源声明"));
        JsonNode before = JSON.valueToTree(source.getData());

        var qso = V2QsoConversion.convert(source, TARGET);
        var f = qso.getSpec().fields();

        assertThat(qso.getMetadata().getName()).isEqualTo("target-qso");
        assertThat(qso.getSpec().callsignId()).isEqualTo("instance");
        assertThat(qso.getSpec().activityId()).isEqualTo("default-activity");
        assertThat(qso.getSpec().createdAt()).isEqualTo(Instant.parse("2026-01-01T19:04:05Z"));
        assertThat(qso.getSpec().createdBy()).isNull();
        assertThat(qso.getSpec().updatedAt()).isNull();
        assertThat(qso.getSpec().updatedBy()).isNull();
        assertThat(qso.getMetadata().getCreationTimestamp()).isNull();
        assertThat(qso.getImportOrigin()).isNull();
        assertThat(qso.getPendingAudit()).isNull();
        assertThat(qso.getPendingReference()).isNull();
        assertThat(qso.getContactProfileId()).isNull();
        assertThat(qso.getEquipmentReferences()).isEmpty();
        assertThat(qso.getCardSuppressed()).isFalse();
        assertThat(f.qsoDate()).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(f.timeOn()).isEqualTo("16:30");
        assertThat(f.stationCallsign()).isNull();
        assertThat(f.call()).isEqualTo("BG0XYZ");
        assertThat(f.freq()).isEqualByComparingTo("14.074");
        assertThat(f.band()).isNull();
        assertThat(f.txPwr()).isEqualByComparingTo("50");
        assertThat(f.rxPwr()).isEqualByComparingTo("0.5");
        assertThat(f.myRig()).isEqualTo(" 我方设备原文 ");
        assertThat(f.myAntenna()).isEqualTo("天线原文");
        assertThat(f.myCity()).isEqualTo(" 我方地点 ");
        assertThat(f.rig()).isEqualTo("对方设备");
        assertThat(f.antenna()).isEqualTo("对方天线");
        assertThat(f.qth()).isEqualTo("对方地点");
        assertThat(f.address()).isNull();
        assertThat(f.myGridsquare()).isNull();
        assertThat(f.gridsquare()).isNull();
        assertThat(f.details().operator()).isEqualTo("BG0TST/P");
        assertThat(f.details().rstSent()).isEqualTo("-12");
        assertThat(f.details().rstRcvd()).isEqualTo("-06");
        assertThat(f.details().notes()).isEqualTo(" 原备注\nCOMMENT: 原文；NOTES: 仍是原文 \n");
        assertThat(f.details().comment()).isNull();
        assertThat(f.details().qslmsg()).isNull();
        JsonNode after = JSON.valueToTree(source.getData());
        assertThat(after).isEqualTo(before);
        assertThat(QsoInput.validateHistorical(QsoInput.from(f)).qsoDate()).isEqualTo(f.qsoDate());
    }

    @ParameterizedTest
    @CsvSource({
        "UTC,0030,2026-01-01,00:30", "GMT,00:30:00,2026-01-01,00:30:00", "Z,003001,2026-01-01,00:30:01",
        "UTC+8,0030,2025-12-31,16:30", "GMT-5,2330,2026-01-02,04:30", "UTC+05:30,0600,2026-01-01,00:30",
        "GMT-0330,233000,2026-01-02,03:00:00", "UTC ＋ 8,0030,2025-12-31,16:30",
        "北京时间,0030,2025-12-31,16:30", "ASIA/SHANGHAI,0030,2025-12-31,16:30",
        "UTC+14:30,0030,2025-12-31,10:00"
    })
    void honorsEveryExplicitOldTimezoneAndPreservesTimePrecision(String zone, String time, String date, String utcTime) {
        var f = convert(Map.of("date", "2026-01-01", "time", time, "timezone", zone)).getSpec().fields();
        assertThat(f.qsoDate()).isEqualTo(LocalDate.parse(date));
        assertThat(f.timeOn()).isEqualTo(utcTime);
    }

    @Test
    void oldShanghaiSpellingMeansFixedEightHoursEvenDuringHistoricalDaylightSaving() {
        var f = convert(Map.of("date", "1990-07-01", "time", "1200", "timezone", "Asia/Shanghai")).getSpec().fields();
        assertThat(f.timeOn()).isEqualTo("04:00");
    }

    @Test
    void keepsGenuinelyMissingFieldsEmptyAndOnlyUsesExplicitStationCallsign() {
        var source = source(Map.of());
        var empty = V2QsoConversion.convert(source, TARGET);
        var f = empty.getSpec().fields();
        assertThat(f.qsoDate()).isNull();
        assertThat(f.timeOn()).isNull();
        assertThat(f.mode()).isNull();
        assertThat(f.freq()).isNull();
        assertThat(f.txPwr()).isNull();
        assertThat(f.call()).isNull();
        assertThat(f.stationCallsign()).isNull();
        assertThat(f.details()).isNull();
        assertThat(empty.getSpec().createdAt()).isNull();
        var confirmed = V2QsoConversion.convert(source,
            new Target("confirmed-qso", "instance", "default-activity", " bi0tst/p "));
        assertThat(confirmed.getSpec().fields().stationCallsign()).isEqualTo("BI0TST/P");
    }

    @Test
    void preservesIndependentUtcDateAndKnownOffsetTimeWithMissingCounterparts() {
        var dateOnly = convert(Map.of("date", "2026-01-01", "timezone", "UTC")).getSpec().fields();
        assertThat(dateOnly.qsoDate()).isEqualTo(LocalDate.of(2026, 1, 1));
        assertThat(dateOnly.timeOn()).isNull();
        var timeOnly = convert(Map.of("time", "0030", "timezone", "UTC+8")).getSpec().fields();
        assertThat(timeOnly.qsoDate()).isNull();
        assertThat(timeOnly.timeOn()).isEqualTo("16:30");
    }

    @ParameterizedTest
    @CsvSource({"USB,SSB,USB", "lsb,SSB,LSB", "MFSK,MFSK,", "FT8,FT8,", "PSK31,PSK31,"})
    void mapsOnlyKnownModeSemantics(String oldMode, String mode, String submode) {
        var f = convert(Map.of("myRigMode", oldMode)).getSpec().fields();
        assertThat(f.mode()).isEqualTo(mode);
        assertThat(f.details() == null ? null : f.details().submode()).isEqualTo(submode);
    }

    @Test
    void keepsBandSeparateFromFrequencyAndNeverDerivesBandFromNumericFrequency() {
        var band = convert(Map.of("freq", "20M BAND")).getSpec().fields();
        assertThat(band.band()).isEqualTo("20m");
        assertThat(band.freq()).isNull();
        assertThat(band.details()).isNull();
        var numeric = convert(Map.of("freq", ".5")).getSpec().fields();
        assertThat(numeric.freq()).isEqualByComparingTo("0.5");
        assertThat(numeric.band()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"50", "50 W", "50w", "50Watt", "50 watts", "50瓦", "50瓦特", ".5W", "0"})
    void convertsCompleteWattValuesWithoutReinterpretingUnits(String value) {
        var f = convert(Map.of("myRigPwr", value)).getSpec().fields();
        assertThat(f.txPwr()).isEqualByComparingTo(value.startsWith(".5") ? "0.5" : value.equals("0") ? "0" : "50");
        assertThat(f.details()).isNull();
    }

    @Test
    void appendsApprovedUnstructuredValuesToOriginalNotesWithoutParsingOrInventingNumbers() {
        var f = convert(Map.of("freq", "中继名称", "myRigPwr", " H ", "pwr", "L", "operator", " 某操作员 ",
            "remarks", "原备注\nCOMMENT: 不反拆")).getSpec().fields();
        assertThat(f.freq()).isNull();
        assertThat(f.band()).isNull();
        assertThat(f.txPwr()).isNull();
        assertThat(f.rxPwr()).isNull();
        assertThat(f.details().operator()).isNull();
        assertThat(f.details().notes()).isEqualTo("原备注\nCOMMENT: 不反拆\n原频率：中继名称\n原我方功率： H \n原对方功率：L\n原操作员： 某操作员 ");
        assertThat(f.details().comment()).isNull();
        assertThat(f.stationCallsign()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"H", "M", "L", "h", "m", "l"})
    void retainsEveryPowerLevelAsNotes(String value) {
        var f = convert(Map.of("myRigPwr", value)).getSpec().fields();
        assertThat(f.txPwr()).isNull();
        assertThat(f.details().notes()).isEqualTo("原我方功率：" + value);
    }

    @ParameterizedTest
    @CsvSource({"bg0tst/p,BG0TST/P", "ABC123,ABC123", "/,/", "123,123"})
    void classifiesOperatorExactlyByTheConfirmedCharacterRule(String old, String expected) {
        var f = convert(Map.of("operator", old)).getSpec().fields();
        assertThat(f.details().operator()).isEqualTo(expected);
        assertThat(f.details().notes()).isNull();
        assertThat(f.stationCallsign()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"张三", "BG0TST/P 姓名", "BG0 TST", "BG0-TST", "BG0_TST"})
    void keepsNonCallsignOperatorAsOriginalNotes(String value) {
        var f = convert(Map.of("operator", value)).getSpec().fields();
        assertThat(f.details().operator()).isNull();
        assertThat(f.details().notes()).isEqualTo("原操作员：" + value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"5 mW", "5 kW", "5 dBm", "5 H", "5 W/10W", "5 W extra", "-5W"})
    void reportsUnconfirmedPowerFormatsInsteadOfTheOldNumericPrefixTruncation(String value) {
        assertProblem(source(Map.of("myRigPwr", value)), "/spec/myRigPwr", "UNSUPPORTED_POWER");
    }

    @ParameterizedTest
    @CsvSource({
        "date,2026-02-30,INVALID_DATE", "date,20260101,INVALID_DATE", "date,1929-12-31,INVALID_DATE",
        "time,2400,INVALID_TIME", "time,12:60,INVALID_TIME", "time,123,INVALID_TIME", "time,120000.1,INVALID_TIME",
        "timezone,CST,UNKNOWN_TIMEZONE", "timezone,+08:00,UNKNOWN_TIMEZONE",
        "timezone,UTC+15,INVALID_TIMEZONE_OFFSET", "timezone,UTC+0860,INVALID_TIMEZONE_OFFSET",
        "sceneType,SWL,UNSUPPORTED_SCENE", "sceneType,EYEBALL,UNSUPPORTED_SCENE",
        "myRigMode,unknown,UNSUPPORTED_MODE", "myRigMode,FT4,UNSUPPORTED_MODE", "freq,0,NON_POSITIVE_FREQUENCY"
    })
    void reportsTheSpecificSourceFieldForUnresolvedValues(String field, String value, String code) {
        assertProblem(source(Map.of(field, value)), "/spec/" + field, code);
    }

    @Test
    void refusesAmbiguousTimezoneAndLocalDateRatherThanInventingMissingFacts() {
        assertProblem(source(Map.of("date", "2026-01-01", "time", "1200")), "/spec/timezone", "TIMEZONE_REQUIRED_FOR_CONVERSION");
        assertProblem(source(Map.of("date", "2026-01-01", "timezone", "UTC+8")), "/spec/time", "LOCAL_DATE_REQUIRES_TIME");
        assertProblem(source(Map.of("date", "1930-01-01", "time", "0000", "timezone", "UTC+8")), "/spec/date", "UTC_DATE_OUT_OF_RANGE");
    }

    @Test
    void doesNotSilentlyCoerceFieldTypesOrTruncateLongText() {
        assertProblem(source(Map.of("freq", 14.074)), "/spec/freq", "INVALID_FIELD_TYPE");
        assertProblem(source(Map.of("myRig", "x".repeat(501))), "/spec/myRig", "FIELD_TOO_LONG");
        assertProblem(source(Map.of("myRig", " " + "x".repeat(500))), "/spec/myRig", "FIELD_TOO_LONG");
        assertProblem(source(Map.of("remarks", " " + "x".repeat(10000))), "/spec/remarks", "FIELD_TOO_LONG");
        assertProblem(source(Map.of("remarks", "x".repeat(10000), "myRigPwr", "H")), "/spec/remarks", "COMBINED_NOTES_TOO_LONG");
    }

    @Test
    void verifiesFixedSourceIdentityAndTargetInputsWithoutPrivateDiagnostics() {
        var wrong = source(Map.of("remarks", "不可出现在错误诊断中的原文"));
        wrong.getData().put("apiVersion", "other/v1");
        assertProblem(wrong, "/kind", "SOURCE_IDENTITY_MISMATCH");
        wrong.getData().put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        wrong.getData().put("kind", "CardRecord");
        assertProblem(wrong, "/kind", "SOURCE_IDENTITY_MISMATCH");
        var missing = source(Map.of());
        map(missing, "metadata").remove("name");
        assertProblem(missing, "/metadata/name", "SOURCE_IDENTITY_REQUIRED");
        assertThatThrownBy(() -> V2QsoConversion.convert(source(Map.of()), new Target("id", "", "activity", null)))
            .isInstanceOfSatisfying(InvalidConversion.class, e -> {
                assertThat(e.path()).isEqualTo("/target/callsignId");
                assertThat(e.code()).isEqualTo("TARGET_ID_REQUIRED");
            });
        var invalidTime = source(Map.of());
        map(invalidTime, "metadata").put("creationTimestamp", "2026-01-01 08:00:00");
        assertProblem(invalidTime, "/metadata/creationTimestamp", "INVALID_CREATION_TIME");
    }

    @Test
    void retryKeepsObjectIdentityAndInitialBusinessRevisionStableWithoutSharingMutableObjects() {
        var source = source(Map.of("callSign", "BG0TST"));
        var first = V2QsoConversion.convert(source, TARGET);
        var second = V2QsoConversion.convert(source, TARGET);
        assertThat(second).isNotSameAs(first);
        assertThat(second.getMetadata()).isNotSameAs(first.getMetadata());
        assertThat(second.getMetadata().getName()).isEqualTo(first.getMetadata().getName());
        assertThat(second.getSpec()).isEqualTo(first.getSpec());
        assertThat(second.getBusinessRevision()).isNotBlank().isEqualTo(first.getBusinessRevision());
        var other = V2QsoConversion.convert(source, new Target("other-qso", "other-instance", "other-default", null));
        assertThat(other.getBusinessRevision()).isNotEqualTo(first.getBusinessRevision());
    }

    @Test
    void completeObjectSurvivesExtensionJsonRoundTripWithHistoricalNullsAndExactText() {
        var source = source(Map.of("date", "2026-01-01", "time", "0010", "timezone", "UTC+8",
            "myRigMode", "USB", "myRigPwr", "M", "remarks", " 原始备注\r\n第二行 ", "operator", "bg0tst/p"));
        var original = V2QsoConversion.convert(source, TARGET);
        var restored = JsonUtils.jsonToObject(JsonUtils.objectToJson(original), Qso.class);

        assertThat(restored.getMetadata().getName()).isEqualTo(original.getMetadata().getName());
        assertThat(restored.getSpec()).isEqualTo(original.getSpec());
        assertThat(restored.getBusinessRevision()).isEqualTo(original.getBusinessRevision());
        assertThat(restored.getSpec().fields().details().notes()).isEqualTo(" 原始备注\r\n第二行 \n原我方功率：M");
        assertThat(restored.getSpec().fields().timeOn()).isEqualTo("16:10");
        assertThat(restored.getSpec().createdBy()).isNull();
        assertThat(restored.getSpec().createdAt()).isNull();
        assertThat(restored.getImportOrigin()).isNull();
    }

    @Test
    void haloStorageOmitsUnknownQsoFactsAndSchemaDoesNotRequireThem() {
        var qso = convert(Map.of());
        JsonNode stored = JsonUtils.mapper().valueToTree(qso);
        JsonNode schema = Scheme.buildFromType(Qso.class).openApiSchema();
        JsonNode specSchema = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        for (String field : List.of("createdBy", "createdAt", "updatedBy", "updatedAt")) {
            assertOmittedAllowed(stored.path("spec"), specSchema, field);
        }
        JsonNode fieldsSchema = resolve(schema, specSchema.path("properties").path("fields"));
        for (String field : List.of("qsoDate", "timeOn", "stationCallsign", "call", "mode", "band", "freq",
            "myCity", "myGridsquare", "qth", "address", "gridsquare", "callSubject", "myRig", "myAntenna",
            "myFeedline", "txPwr", "rig", "antenna", "feedline", "rxPwr", "details")) {
            assertOmittedAllowed(stored.path("spec").path("fields"), fieldsSchema, field);
        }
    }

    @Test
    void haloStorageOmitsMissingDetailFactsWhenOriginalNotesRemainPresent() {
        var qso = convert(Map.of("remarks", " 原备注 "));
        JsonNode stored = JsonUtils.mapper().valueToTree(qso);
        JsonNode schema = Scheme.buildFromType(Qso.class).openApiSchema();
        JsonNode spec = resolve(schema, resolve(schema, schema).path("properties").path("spec"));
        JsonNode fields = resolve(schema, spec.path("properties").path("fields"));
        JsonNode details = resolve(schema, fields.path("properties").path("details"));
        for (String field : List.of("operator", "ownerCallsign", "qsoDateOff", "timeOff", "submode", "rstSent", "rstRcvd", "comment")) {
            assertOmittedAllowed(stored.path("spec").path("fields").path("details"), details, field);
        }
        assertThat(stored.at("/spec/fields/details/notes").textValue()).isEqualTo(" 原备注 ");
    }

    private static void assertOmittedAllowed(JsonNode stored, JsonNode schema, String field) {
        assertThat(stored.has(field)).as(field + " unknown value is omitted by Halo storage serialization").isFalse();
        assertThat(schema.path("properties").has(field)).as(field + " schema is declared").isTrue();
        for (var required : schema.path("required")) {
            assertThat(required.textValue()).as(field + " may be omitted by storage").isNotEqualTo(field);
        }
    }

    private static JsonNode resolve(JsonNode schema, JsonNode definition) {
        if (!definition.has("$ref")) { return definition; }
        JsonNode resolved = schema.at(definition.path("$ref").asText().substring(1));
        assertThat(resolved.isMissingNode()).isFalse();
        return resolved;
    }

    private static Qso convert(Map<String, ?> spec) { return V2QsoConversion.convert(source(spec), TARGET); }

    private static void assertProblem(Unstructured source, String path, String code) {
        assertThatThrownBy(() -> V2QsoConversion.convert(source, TARGET))
            .isInstanceOfSatisfying(InvalidConversion.class, error -> {
                assertThat(error.path()).isEqualTo(path);
                assertThat(error.code()).isEqualTo(code);
                assertThat(error.getMessage()).isEqualTo("2.3.35 QSO requires review: " + path + " (" + code + ")");
            });
    }

    private static Unstructured source(Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "QsoRecord");
        data.put("metadata", new LinkedHashMap<>(Map.of("name", "synthetic-old-qso")));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Unstructured source, String key) {
        return (Map<String, Object>) source.getData().get(key);
    }
}
