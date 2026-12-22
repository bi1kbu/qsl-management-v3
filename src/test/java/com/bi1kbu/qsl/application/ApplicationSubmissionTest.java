package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.application.ApplicationSubmission.Selection;
import com.bi1kbu.qsl.application.BureauProposalModels.Details;
import com.bi1kbu.qsl.application.CardApplication.Contact;
import com.bi1kbu.qsl.application.CardApplication.Delivery;
import com.bi1kbu.qsl.application.CardApplication.Kind;
import com.bi1kbu.qsl.application.CardApplication.Route;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class ApplicationSubmissionTest {
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final Contact CONTACT = new Contact("收件人", null, "完整地址", null, null, null);
    private static final Details BUREAU = new Details("合成卡片局", "中国", "卡片局收件人", null, "完整中转地址",
        null, null, null, null);

    @Test
    void normalizesFullCallButPreservesPortableAndPrefixForms() {
        var portable = validate(submission(Kind.EYEBALL, " bg1abc/p ", eyeballSelections(1), direct(CONTACT)));
        var prefixed = validate(submission(Kind.EYEBALL, " ve3/bg1abc ", eyeballSelections(1), direct(CONTACT)));

        assertThat(portable.call()).isEqualTo("BG1ABC/P");
        assertThat(prefixed.call()).isEqualTo("VE3/BG1ABC");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t "})
    void requiresTheApplicantsFullCall(String call) {
        invalid("本次换卡使用的呼号", () -> validate(submission(Kind.EYEBALL, call, eyeballSelections(1), direct(CONTACT))));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5})
    void usesTheInstancesCurrentEyeballDesignLimitWithoutTruncating(int maximum) {
        var selected = eyeballSelections(maximum);

        assertThat(ApplicationSubmission.validate(submission(Kind.EYEBALL, "BG1ABC", selected, direct(CONTACT)),
            maximum).selections()).containsExactlyElementsOf(selected);
        invalid("1至" + maximum + "种卡款", () -> ApplicationSubmission.validate(
            submission(Kind.EYEBALL, "BG1ABC", eyeballSelections(maximum + 1), direct(CONTACT)), maximum));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void rejectsMissingAndEmptySelections(Kind kind) {
        invalid("须选择", () -> validate(submission(kind, "BG1ABC", null, direct(CONTACT))));
        invalid("须选择", () -> validate(submission(kind, "BG1ABC", List.of(), direct(CONTACT))));
    }

    @Test
    void allowsOnlyOneEyeballCardPerDesignAfterTrimmingIds() {
        invalid("同一卡款每次只能选择一张", () -> validate(submission(Kind.EYEBALL, "BG1ABC",
            List.of(new Selection(null, "design-a"), new Selection(null, " design-a ")), direct(CONTACT))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"qso-a", "", " "})
    void eyeballSelectionsCannotCarryQsoIds(String qsoId) {
        invalid("眼球申请不能附带通联记录", () -> validate(submission(Kind.EYEBALL, "BG1ABC",
            List.of(new Selection(qsoId, "design-a")), direct(CONTACT))));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 20})
    void acceptsOneThroughTwentyQsosIndependentlyOfTheEyeballLimit(int count) {
        var selected = qslSelections(count);

        assertThat(ApplicationSubmission.validate(submission(Kind.QSL, "BG1ABC", selected, direct(CONTACT)), 1)
            .selections()).containsExactlyElementsOf(selected);
    }

    @Test
    void rejectsTwentyOneQsosWithoutTruncation() {
        invalid("1至20条通联", () -> validate(submission(Kind.QSL, "BG1ABC", qslSelections(21), direct(CONTACT))));
    }

    @Test
    void cannotSelectTheSameQsoAgainWithAnotherDesign() {
        invalid("同一通联不能重复选择", () -> validate(submission(Kind.QSL, "BG1ABC",
            List.of(new Selection("qso-a", "design-a"), new Selection(" qso-a ", "design-b")), direct(CONTACT))));
    }

    @ParameterizedTest
    @MethodSource("missingSelectionIds")
    void requiresEachDesignAndEachQslQsoId(Kind kind, Selection selection, String label) {
        invalid(label, () -> validate(submission(kind, "BG1ABC", List.of(selection), direct(CONTACT))));
    }

    @Test
    void rejectsANullSelectionInsteadOfIgnoringIt() {
        invalid("申请选项不能为空", () -> validate(submission(Kind.QSL, "BG1ABC",
            Arrays.asList((Selection) null), direct(CONTACT))));
    }

    @Test
    void directDeliveryKeepsDistrictAndStreetSeparateAndPreservesTheirChineseText() {
        var contact = new Contact(" 收件人张三 ", " 北京市海淀区 ", " 合成路1号  501室 ", " ", null, "\t");
        var result = validate(submission(Kind.EYEBALL, "BG1ABC", eyeballSelections(1), direct(contact)));

        assertThat(result.delivery()).isEqualTo(direct(new Contact("收件人张三", "北京市海淀区", "合成路1号  501室",
            null, null, null)));
    }

    @ParameterizedTest
    @MethodSource("invalidDirectContact")
    void directDeliveryRequiresRecipientStreetAndSingleLines(Contact contact, String label) {
        invalid(label, () -> validate(submission(Kind.EYEBALL, "BG1ABC", eyeballSelections(1), direct(contact))));
    }

    @ParameterizedTest
    @MethodSource("invalidRoutes")
    void deliveryMustChooseOneCompleteRoute(Delivery delivery, String message) {
        invalid(message, () -> validate(submission(Kind.EYEBALL, "BG1ABC", eyeballSelections(1), delivery)));
    }

    @Test
    void formalBureauDeliveryNeedsNoApplicantsDirectContact() {
        var result = validate(submission(Kind.QSL, "BG1ABC", qslSelections(1),
            new Delivery(Route.BUREAU, null, " bureau-a ", null)));

        assertThat(result.delivery()).isEqualTo(new Delivery(Route.BUREAU, null, "bureau-a", null));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void formalBureauDeliveryRequiresAnExistingBureauId(String bureauId) {
        invalid("卡片局编号", () -> validate(submission(Kind.QSL, "BG1ABC", qslSelections(1),
            new Delivery(Route.BUREAU, null, bureauId, null))));
    }

    @ParameterizedTest
    @EnumSource(value = Route.class, names = {"BUREAU", "PROPOSED_BUREAU"})
    void cannotCombineAFormalBureauAndAProposal(Route route) {
        invalid("不能同时", () -> validate(submission(Kind.QSL, "BG1ABC", qslSelections(1),
            new Delivery(route, null, "bureau-a", BUREAU))));
    }

    @Test
    void proposedBureauAcceptsFourRequiredFactsWithTheOtherFactsAbsent() {
        var proposed = new Details(" 合成卡片局 ", " 中国 ", " 卡片局收件人 ", null, " 完整中转地址 ",
            " ", null, " ", null);
        var result = validate(submission(Kind.QSL, "BG1ABC", qslSelections(1),
            new Delivery(Route.PROPOSED_BUREAU, null, null, proposed)));

        assertThat(result.delivery()).isEqualTo(new Delivery(Route.PROPOSED_BUREAU, null, null, BUREAU));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void proposedBureauRequiresAllFourFactsAndDoesNotInventRecipientFromName(int missing) {
        String[] fields = {"合成卡片局", "中国", "卡片局收件人", "完整中转地址"};
        String[] labels = {"卡片局名称", "国家或地区", "收件名称", "详细地址"};
        fields[missing] = null;
        var proposed = new Details(fields[0], fields[1], fields[2], null, fields[3], null, null, null, null);

        invalid(labels[missing], () -> validate(submission(Kind.QSL, "BG1ABC", qslSelections(1),
            new Delivery(Route.PROPOSED_BUREAU, null, null, proposed))));
    }

    @Test
    void acceptsACanonicalUnpaddedUrlBase64TokenContainingAll256Bits() {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) 0xff);
        bytes[0] = (byte) 0xfb;
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var input = new ApplicationSubmission("request-a", token, Kind.EYEBALL, "BG1ABC", eyeballSelections(1),
            direct(CONTACT), "visitor@example.invalid", null);

        assertThat(token).hasSize(43).contains("-", "_").doesNotContain("=");
        assertThat(validate(input).progressToken()).isEqualTo(token);
        assertThat(Base64.getUrlDecoder().decode(token)).containsExactly(bytes);
    }

    @ParameterizedTest
    @MethodSource("invalidProgressTokens")
    void rejectsAbsentMalformedAndNoncanonicalProgressTokens(String token) {
        var input = new ApplicationSubmission("request-a", token, Kind.EYEBALL, "BG1ABC", eyeballSelections(1),
            direct(CONTACT), "visitor@example.invalid", null);

        invalid("申请查询凭据无效", () -> validate(input));
    }

    @ParameterizedTest
    @MethodSource("invalidNotificationEmails")
    void everyNewApplicationRequiresAValidNotificationEmail(Kind kind, String email) {
        var selected = kind == Kind.EYEBALL ? eyeballSelections(1) : qslSelections(1);
        var input = new ApplicationSubmission("request-a", TOKEN, kind, "BG1ABC", selected,
            direct(CONTACT), email, null);

        invalid("邮箱", () -> validate(input));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void keepsTheRequiredNotificationEmailAfterTrimming(Kind kind) {
        var selected = kind == Kind.EYEBALL ? eyeballSelections(1) : qslSelections(1);
        var input = new ApplicationSubmission("request-a", TOKEN, kind, "BG1ABC", selected,
            direct(CONTACT), " Visitor@example.invalid ", null);

        assertThat(validate(input).email()).isEqualTo("Visitor@example.invalid");
    }

    private static Stream<Arguments> invalidNotificationEmails() {
        return Arrays.stream(Kind.values()).flatMap(kind -> Stream.of(null, "", " \t ",
            "visitor", "@example.invalid", "visitor@", "with space@example.invalid", "x".repeat(321))
            .map(email -> Arguments.of(kind, email)));
    }

    private static Stream<Arguments> missingSelectionIds() {
        return Stream.of(
            Arguments.of(Kind.EYEBALL, new Selection(null, null), "卡款编号"),
            Arguments.of(Kind.EYEBALL, new Selection(null, " "), "卡款编号"),
            Arguments.of(Kind.QSL, new Selection("qso-a", null), "卡款编号"),
            Arguments.of(Kind.QSL, new Selection("qso-a", " "), "卡款编号"),
            Arguments.of(Kind.QSL, new Selection(null, "design-a"), "通联编号"),
            Arguments.of(Kind.QSL, new Selection(" ", "design-a"), "通联编号"));
    }

    private static Stream<Arguments> invalidDirectContact() {
        return Stream.of(
            Arguments.of(new Contact("收件人", "北京\n海淀", "路1号", null, null, null), "行政区"),
            Arguments.of(new Contact("收件人", null, "路1号\r楼2层", null, null, null), "详细地址"),
            Arguments.of(new Contact("收件人", null, "路1号", "中\r\n国", null, null), "国家或地区"),
            Arguments.of(new Contact(null, null, "完整地址", null, null, null), "收件人"),
            Arguments.of(new Contact(" ", null, "完整地址", null, null, null), "收件人"),
            Arguments.of(new Contact("收件人", "北京市", null, null, null, null), "详细地址"),
            Arguments.of(new Contact("收件人", null, " ", null, null, null), "详细地址"));
    }

    private static Stream<Arguments> invalidRoutes() {
        return Stream.of(
            Arguments.of(null, "请选择寄送方式"),
            Arguments.of(new Delivery(null, null, null, null), "请选择寄送方式"),
            Arguments.of(direct(null), "直邮须填写收件资料"),
            Arguments.of(new Delivery(Route.DIRECT, CONTACT, "bureau-a", null), "不能同时选择卡片局"),
            Arguments.of(new Delivery(Route.DIRECT, CONTACT, null, BUREAU), "不能同时选择卡片局"),
            Arguments.of(new Delivery(Route.BUREAU, CONTACT, "bureau-a", null), "不能同时填写直邮收件资料"),
            Arguments.of(new Delivery(Route.PROPOSED_BUREAU, CONTACT, null, BUREAU), "不能同时填写直邮收件资料"),
            Arguments.of(new Delivery(Route.PROPOSED_BUREAU, null, null, null), "须提供新卡片局资料"));
    }

    private static Stream<String> invalidProgressTokens() {
        return Stream.of(null, "", " ", "A".repeat(42), "A".repeat(44), TOKEN + "=",
            "+" + "A".repeat(42), "/" + "A".repeat(42), "*" + "A".repeat(42),
            "A".repeat(42) + "B", " " + TOKEN, TOKEN + "\n");
    }

    private static List<Selection> eyeballSelections(int count) {
        return IntStream.range(0, count).mapToObj(i -> new Selection(null, "design-" + i)).toList();
    }

    private static List<Selection> qslSelections(int count) {
        return IntStream.range(0, count).mapToObj(i -> new Selection("qso-" + i, "design-a")).toList();
    }

    private static Delivery direct(Contact contact) {
        return new Delivery(Route.DIRECT, contact, null, null);
    }

    private static ApplicationSubmission submission(Kind kind, String call, List<Selection> selections,
                                                    Delivery delivery) {
        return new ApplicationSubmission("request-a", TOKEN, kind, call, selections, delivery, "visitor@example.invalid", null);
    }

    private static ApplicationSubmission validate(ApplicationSubmission input) {
        return ApplicationSubmission.validate(input, 2);
    }

    private static void invalid(String reason, Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(400);
            assertThat(error.getReason()).contains(reason);
        });
    }
}
