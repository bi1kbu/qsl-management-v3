package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.bi1kbu.qsl.migration.V2StationProfileConversion.InvalidConversion;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

@SuppressWarnings({"removal", "deprecation"})
class V2StationProfileConversionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void preservesBothRecordedLanguagesAndInitializesSharedContactFieldsWithoutChangingSource() {
        var source = source(Map.of("myCallSign", " bi1kbu/P ", "myName", " 中文收件人 ",
            "myAddress", " 原中文地址\n第二行 ", "myNameEn", " Recipient A ",
            "myAddressEn", " Original Address\nLine 2 ", "myPostalCode", " 100000 ",
            "myTelephone", " +86 010-1234 ", "myEmail", " station@example.invalid ",
            "stationRemarks", " 原台站备注\n仅用于核对 "));
        source.getData().put("status", Map.of("lastModifiedBy", "old-operator", "lastModifiedAt", "2026-11-01 12:00:00"));
        JsonNode before = JSON.valueToTree(source.getData());

        var result = V2StationProfileConversion.convert(source);

        assertThat(result.sourceId()).isEqualTo("old-station");
        assertThat(result.sourceCallsign()).isEqualTo(" bi1kbu/P ");
        assertThat(result.remarks()).isEqualTo(" 原台站备注\n仅用于核对 ");
        assertThat(result.profile()).isEqualTo(new CallsignProfile(null,
            null, " 原中文地址\n第二行 ", " 中文收件人 ", " 100000 ", null,
            " +86 010-1234 ", " station@example.invalid ",
            null, " Original Address\nLine 2 ", " Recipient A ", " 100000 ", null,
            " +86 010-1234 ", " station@example.invalid "));
        assertThat(JSON.<JsonNode>valueToTree(source.getData())).isEqualTo(before);
    }

    @Test
    void missingLanguageAndUnrecordedCountryGridRemainUnknownInsteadOfFallingBack() {
        var result = V2StationProfileConversion.convert(source(Map.of("myName", "中文姓名", "myAddress", "中文地址")));
        var profile = result.profile();
        assertThat(profile).isEqualTo(new CallsignProfile(null, null, "中文地址", "中文姓名",
            null, null, null, null, null, null, null, null, null, null, null));
        assertThat(result.sourceCallsign()).isNull();
        assertThat(result.remarks()).isNull();
        assertThat(JsonUtils.jsonToObject(JsonUtils.objectToJson(profile), CallsignProfile.class)).isEqualTo(profile);

        var englishOnly = V2StationProfileConversion.convert(source(Map.of("myNameEn", "Recipient", "myAddressEn", "Address"))).profile();
        assertThat(englishOnly.addressLine2()).isNull();
        assertThat(englishOnly.recipient()).isNull();
        assertThat(englishOnly.addressLine2En()).isEqualTo("Address");
        assertThat(englishOnly.recipientEn()).isEqualTo("Recipient");
    }

    @Test
    void editingEnglishContactAfterMigrationDoesNotSynchronizeTheChineseContact() {
        var profile = V2StationProfileConversion.convert(source(Map.of("myName", "收件人",
            "myAddress", "中文地址", "myPostalCode", "100000", "myTelephone", "1234",
            "myEmail", "station@example.invalid"))).profile();
        var edited = CallsignProfile.validate(new ApiModels.EditProfile(1L, "BI1KBU",
            profile.grid(), null, profile.addressLine2(), profile.recipient(), profile.postalCode(), profile.country(),
            profile.phone(), profile.email(), null, "New Address", "Another Recipient", "200000", "New Country",
            "5678", "english@example.invalid"));

        assertThat(edited.addressLine2()).isEqualTo("中文地址");
        assertThat(edited.recipient()).isEqualTo("收件人");
        assertThat(edited.postalCode()).isEqualTo("100000");
        assertThat(edited.phone()).isEqualTo("1234");
        assertThat(edited.email()).isEqualTo("station@example.invalid");
        assertThat(edited.postalCodeEn()).isEqualTo("200000");
        assertThat(edited.phoneEn()).isEqualTo("5678");
        assertThat(edited.emailEn()).isEqualTo("english@example.invalid");
        assertThat(profile.addressLine2En()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\n"})
    void blankOldFieldsRemainUnknownInBothGroups(String blank) {
        var result = V2StationProfileConversion.convert(source(Map.of("myCallSign", blank,
            "myName", blank, "myNameEn", blank, "myAddress", blank, "myAddressEn", blank,
            "myPostalCode", blank, "myTelephone", blank, "myEmail", blank, "stationRemarks", blank)));
        assertThat(result.profile()).isEqualTo(CallsignProfile.empty());
        assertThat(result.sourceCallsign()).isNull();
        assertThat(result.remarks()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"myCallSign,64", "myName,200", "myNameEn,200", "myAddress,2000", "myAddressEn,2000",
        "myPostalCode,32", "myTelephone,64", "myEmail,320"})
    void oversizedValuesAreReportedWithoutTruncation(String field, int maximum) {
        assertProblem(source(Map.of(field, "x".repeat(maximum + 1))), "/spec/" + field, "FIELD_TOO_LONG");
        V2StationProfileConversion.convert(source(Map.of(field, "x".repeat(maximum))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"myCallSign", "myName", "myNameEn", "myAddress", "myAddressEn", "myPostalCode",
        "myTelephone", "myEmail", "stationRemarks"})
    void wronglyTypedValuesAreNotCoerced(String field) {
        assertProblem(source(Map.of(field, 123)), "/spec/" + field, "INVALID_FIELD_TYPE");
    }

    @Test
    void onlyTheExactOldStationProfileIdentityAndObjectSpecAreAccepted() {
        assertProblem(null, "/", "SOURCE_REQUIRED");
        for (String field : new String[] {"apiVersion", "kind"}) {
            var source = source(Map.of());
            source.getData().put(field, "different");
            assertProblem(source, "/metadata", "SOURCE_IDENTITY_MISMATCH");
        }
        var unnamed = source(Map.of());
        unnamed.getData().put("metadata", Map.of("name", " "));
        assertProblem(unnamed, "/metadata", "SOURCE_IDENTITY_MISMATCH");
        var missingSpec = source(Map.of());
        missingSpec.getData().remove("spec");
        assertProblem(missingSpec, "/spec", "SOURCE_SPEC_REQUIRED");
        var malformedSpec = source(Map.of());
        malformedSpec.getData().put("spec", "not-an-object");
        assertProblem(malformedSpec, "/spec", "SOURCE_SPEC_REQUIRED");
    }

    private static void assertProblem(Unstructured source, String path, String code) {
        assertThatThrownBy(() -> V2StationProfileConversion.convert(source))
            .isInstanceOfSatisfying(InvalidConversion.class, error -> {
                assertThat(error.path()).isEqualTo(path);
                assertThat(error.code()).isEqualTo(code);
            });
    }

    private static Unstructured source(Map<String, ?> spec) {
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", "StationProfile");
        data.put("metadata", Map.of("name", "old-station"));
        data.put("spec", new LinkedHashMap<>(spec));
        return new Unstructured(data);
    }
}
