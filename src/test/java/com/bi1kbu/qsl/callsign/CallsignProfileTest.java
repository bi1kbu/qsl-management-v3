package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.api.ApiModels;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class CallsignProfileTest {
    @Test
    void preservesUnicodeAndUnstructuredContactTextWithoutExternalLookup() {
        var input = new ApiModels.EditProfile(1L, "BI1KBU", " om89ex ", " 北京市海淀区 ", " 测试路  18号 ",
            " 测试收件人 ", "100000", "中国 / 测试地区", "分机 010-1234 #8", "test@example.invalid", null, null, null, null, null, null, null);
        assertThat(CallsignProfile.validate(input)).isEqualTo(new CallsignProfile(
            "om89ex", "北京市海淀区", "测试路  18号", "测试收件人", "100000", "中国 / 测试地区",
            "分机 010-1234 #8", "test@example.invalid", null, null, null, null, null, null, null));
        assertThat(CallsignProfile.mainCallsign(" BI1KBU ")).isEqualTo("BI1KBU");
    }

    @Test
    void emptyOptionalFieldsRemainUnknown() {
        var input = new ApiModels.EditProfile(1L, "BI1KBU", null, null, "", " ", null, "\t", "", null,
            null, "", " ", null, "\t", "", null);
        assertThat(CallsignProfile.validate(input)).isEqualTo(CallsignProfile.empty());
    }

    @Test
    void englishContactIsIndependentAndDoesNotFillOrTranslateTheChineseGroup() {
        var input = new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, null, null, null, null,
            null, " 18 Test Road (北京) ", " Recipient A ", " 200000 ", " Test Region ", " +86 010-1234 ", " en@example.invalid ");
        assertThat(CallsignProfile.validate(input)).isEqualTo(new CallsignProfile(
            null, null, null, null, null, null, null, null, null, "18 Test Road (北京)", "Recipient A", "200000",
            "Test Region", "+86 010-1234", "en@example.invalid"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "BI1KBU/P", "BI1KBU/MM", "/BI1KBU", "all", " ALL "})
    void rejectsMissingMainCallsignOrActivitySuffix(String callsign) {
        invalid(() -> CallsignProfile.mainCallsign(callsign));
    }

    @Test
    void boundsMainCallsignLengthWithoutAddingUnconfirmedCountryRules() {
        assertThat(CallsignProfile.mainCallsign("A".repeat(64))).hasSize(64);
        invalid(() -> CallsignProfile.mainCallsign("A".repeat(65)));
    }

    @Test
    void comparisonKeyNormalizesOnlyWhitespaceAndCaseWithoutRevalidatingStoredData() {
        assertThat(CallsignProfile.mainCallsignKey(" bi1kbu ")).isEqualTo("BI1KBU");
        assertThat(CallsignProfile.mainCallsignKey(" all ")).isEqualTo("ALL");
        assertThat(CallsignProfile.mainCallsign(" bi1kbu ")).isEqualTo("BI1KBU");
    }

    @ParameterizedTest
    @ValueSource(strings = {"OM", "OM89", "OM89EX", "OM89EX12", "om89ex"})
    void acceptsKnownGridPrecisions(String grid) {
        var input = new ApiModels.EditProfile(1L, "BI1KBU", grid, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(CallsignProfile.validate(input).grid()).isEqualTo(grid);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ZZ99", "OM8", "OM89ZZ", "OM89EX123"})
    void rejectsMalformedGrid(String grid) {
        invalid(() -> CallsignProfile.validate(
            new ApiModels.EditProfile(1L, "BI1KBU", grid, null, null, null, null, null, null, null, null, null, null, null, null, null, null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-at", "@example.invalid", "test@", "a@@b", "a b@example.invalid"})
    void rejectsClearlyMalformedOptionalEmail(String email) {
        invalid(() -> CallsignProfile.validate(
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, null, null, null, email, null, null, null, null, null, null, null)));
        invalid(() -> CallsignProfile.validate(
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, null, null, null, null, null, null, null, null, null, null, email)));
    }

    @ParameterizedTest
    @MethodSource("oversizedContacts")
    void rejectsOversizedContactValuesInsteadOfTruncating(ApiModels.EditProfile input) {
        invalid(() -> CallsignProfile.validate(input));
    }

    private static Stream<ApiModels.EditProfile> oversizedContacts() {
        return Stream.of(
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, "地".repeat(2001), null, null, null, null, null, null, null, null, null, null, null, null),
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, "人".repeat(201), null, null, null, null, null, null, null, null, null, null, null),
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, "1".repeat(33), null, null, null, null, null, null, null, null, null, null),
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, null, "国".repeat(201), null, null, null, null, null, null, null, null, null),
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, null, null, "1".repeat(65), null, null, null, null, null, null, null, null),
            new ApiModels.EditProfile(1L, "BI1KBU", null, null, null, null, null, null, null, "a".repeat(319) + "@b", null, null, null, null, null, null, null))
            .flatMap(input -> Stream.of(input, new ApiModels.EditProfile(1L, "BI1KBU",
                null, null, null, null, null, null, null, null, input.addressLine1(), input.addressLine2(), input.recipient(),
                input.postalCode(), input.country(), input.phone(), input.email())));
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
    }
}
