package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.ACCESS_RESTRICTED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.INVALID_RESPONSE;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.LOGIN_REQUIRED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.REMOTE_ERROR;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.RESOURCE_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class QrzXmlParserTest {
    private final QrzXmlParser parser = new QrzXmlParser();

    @Test
    void extractsOnlyTheRequestedCallsignEmailWithOriginalFieldEvidence() {
        var lookup = parser.parse(" bg0tst ", response(
            "<call>BG0TST</call><email>  station+qsl@example.invalid  </email>"
                + "<unknown><email>other@example.invalid</email></unknown>", ""));

        assertThat(lookup.candidates().source()).isEqualTo(QrzEmailCandidates.Source.OFFICIAL_XML);
        assertThat(lookup.candidates().outcome()).isEqualTo(QrzEmailCandidates.Outcome.CANDIDATES_FOUND);
        assertThat(lookup.candidates().candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.address()).isEqualTo("station+qsl@example.invalid");
            assertThat(candidate.evidence()).singleElement().satisfies(evidence -> {
                assertThat(evidence.location()).isEqualTo(QrzEmailCandidates.Location.XML_EMAIL_FIELD);
                assertThat(evidence.section()).isEqualTo("Callsign/email");
                assertThat(evidence.originalValue()).isEqualTo("  station+qsl@example.invalid  ");
                assertThat(evidence.context()).contains("BG0TST", "station+qsl@example.invalid");
            });
        });
    }

    @Test
    void acceptsNamespacePrefixesWithoutDependingOnElementOrder() {
        var lookup = parser.parse("BG0TST", """
            <q:QRZDatabase xmlns:q="http://www.qrz.com" version="1.34">
              <q:Session><q:Count>1</q:Count><q:Key>synthetic-session</q:Key></q:Session>
              <q:Callsign><q:email>station@example.invalid</q:email><q:call>BG0TST</q:call></q:Callsign>
            </q:QRZDatabase>
            """);
        assertThat(lookup.candidates().candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<email/>", "<email> </email>"})
    void distinguishesAnAbsentEmailFromAnInvalidLookup(String field) {
        var lookup = parser.parse("BG0TST", response("<call>BG0TST</call>" + field, ""));
        assertThat(lookup.candidates().outcome()).isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
        assertThat(lookup.candidates().candidates()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Session Timeout", "Invalid session key", "password incorrect"})
    void reportsAuthenticationErrorsBeforeReadingAnyEmail(String error) {
        rejected(response("<call>BG0TST</call><email>station@example.invalid</email>",
            "<Error>" + error + "</Error>"), LOGIN_REQUIRED);
    }

    @Test
    void rejectsMissingSessionAndIncompleteSubscriptionAccess() {
        rejected(response("<call>BG0TST</call>", "").replace("<Key>synthetic-session</Key>", ""),
            LOGIN_REQUIRED);
        rejected(response("<call>BG0TST</call>", "<SubExp>non-subscriber</SubExp>"), ACCESS_RESTRICTED);
        rejected(response("<call>BG0TST</call>", "<Message>A subscription is required</Message>"),
            ACCESS_RESTRICTED);
        rejected(response("<call>BG0TST</call>", "<Error>Connection refused</Error>"), ACCESS_RESTRICTED);
        rejected(response("<call>BG0TST</call>", "<Error>Callsign not found</Error>"), REMOTE_ERROR);
    }

    @Test
    void keepsAnInformationalMessageAlongsideAnExplicitEmail() {
        var lookup = parser.parse("BG0TST", response(
            "<call>BG0TST</call><email>station@example.invalid</email>",
            "<SubExp>non-subscriber</SubExp><Message>A subscription is required for complete data</Message>"));
        assertThat(lookup.candidates().candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid");
        assertThat(lookup.candidates().notices()).containsExactly("A subscription is required for complete data",
            "QRZ XML 订阅权限受限，仅显示本次实际返回的资料；缺失字段不代表对方未提供。");
        assertThat(lookup.candidates().notices().toString()).doesNotContain("synthetic-session");
    }

    @Test
    void keepsNonErrorNoticesWithoutClaimingTheyAreFailures() {
        var lookup = parser.parse("BG0TST", response("<call>BG0TST</call>", "<Message>Service notice</Message>"));
        assertThat(lookup.candidates().outcome()).isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
        assertThat(lookup.candidates().notices()).containsExactly("Service notice");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "<html><body>login</body></html>", "<QRZDatabase>",
        "<QRZDatabase xmlns='http://www.qrz.com'/>",
        "<QRZDatabase xmlns='https://unexpected.example.invalid'/>"})
    void rejectsMissingMalformedOrUnexpectedResponses(String xml) {
        rejected(xml, INVALID_RESPONSE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<call>BG0OTHER</call>", "<email>station@example.invalid</email>",
        "<call>BG0TST</call><email>not-an-email</email>",
        "<call>BG0TST</call><email>a@example.invalid,b@example.invalid</email>",
        "<call>BG0TST</call><email>a@example.invalid</email><email>b@example.invalid</email>",
        "<call>BG0TST</call><email xmlns='urn:unexpected'>a@example.invalid</email>",
        "<call>BG0TST</call><email><value>a@example.invalid</value></email>",
        "<call>BG0TST</call><call>BG0TST</call>"})
    void rejectsMismatchedDuplicateForeignOrInvalidFields(String fields) {
        rejected(response(fields, ""), INVALID_RESPONSE);
    }

    @Test
    void rejectsUnknownNamespacesAndUndocumentedNamespaceFreeFormats() {
        String xml = response("<call>BG0TST</call>", "");
        rejected(xml.replace("http://www.qrz.com", "https://unexpected.example.invalid"), INVALID_RESPONSE);
        rejected(xml.replace(" xmlns='http://www.qrz.com'", "").replace("version='1.34'", ""),
            INVALID_RESPONSE);
    }

    @Test
    void acceptsTheNamespaceFreeFormatInTheOfficialVersion134Examples() {
        String xml = response("<call>BG0TST</call><email>station@example.invalid</email>", "")
            .replace(" xmlns='http://www.qrz.com'", "");
        assertThat(parser.parse("BG0TST", xml).candidates().candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid");
        rejected(xml.replace("<email>", "<email xmlns='urn:unexpected'>"), INVALID_RESPONSE);
    }

    @Test
    void refusesDtdAndExternalEntitiesWithoutAccessingTheirTargets() {
        String xml = response("<call>BG0TST</call><email>&xxe;</email>", "");
        rejected("<!DOCTYPE QRZDatabase [<!ENTITY xxe SYSTEM 'file:///unreadable-synthetic-secret'>]>" + xml,
            INVALID_RESPONSE);
        rejected("<!DOCTYPE QRZDatabase SYSTEM 'https://example.invalid/no-network'>" + xml, INVALID_RESPONSE);
        rejected("<!DOCTYPE QRZDatabase [<!ENTITY xxe 'station@example.invalid'>]>" + xml, INVALID_RESPONSE);
    }

    @Test
    void rejectsOversizedAndOverdeepInputs() {
        rejected(" ".repeat(QrzXmlParser.MAX_XML_CHARS) + "<QRZDatabase/>", RESOURCE_LIMIT);
        rejected(response("<call>BG0TST</call>" + "<x>".repeat(70) + "</x>".repeat(70), ""),
            INVALID_RESPONSE);
    }

    @Test
    void doesNotRetainResponseContentOrCredentialsInExceptions() {
        assertThatThrownBy(() -> parser.parse("BG0TST", response("<call>BG0TST</call>",
            "<Error>private@example.invalid synthetic-session</Error>")))
            .isInstanceOf(QrzEmailParseException.class).hasNoCause()
            .hasMessageNotContaining("private@example.invalid").hasMessageNotContaining("synthetic-session");
    }

    @Test
    void extractsMailingFieldsWithoutGuessingCountryPhoneOrManager() {
        var result = parser.parse("BG0TST", response(
            "<call>BG0TST</call><name_fmt>示例俱乐部</name_fmt><fname>Ignored</fname><name>Name</name>"
                + "<attn>c/o Example Contact</attn><addr1>12 Example Road</addr1><addr2>Example City</addr2>"
                + "<state>EX</state><zip>00123</zip><country>Mailing Country</country><land>Callsign Country</land>"
                + "<AreaCode>555</AreaCode><qslmgr>Contact the manager first</qslmgr><mqsl>0</mqsl>"
                + "<email>station@example.invalid</email><unknown>unrelated-private-value</unknown>", ""));
        var profile = result.profile();
        assertThat(profile.recipient()).isEqualTo("示例俱乐部");
        assertThat(profile.address()).isEqualTo("c/o Example Contact\n12 Example Road\nExample City\nEX");
        assertThat(profile.country()).isEqualTo("Mailing Country");
        assertThat(profile.postalCode()).isEqualTo("00123");
        assertThat(profile.phone()).isNull();
        assertThat(profile.instructions()).isEqualTo("qslmgr: Contact the manager first\nmqsl: 0");
        assertThat(profile.source()).isEqualTo("https://xmldata.qrz.com/xml/current/");
        assertThat(profile.rawText()).contains("name_fmt: 示例俱乐部", "attn: c/o Example Contact", "addr1: 12 Example Road")
            .doesNotContain("synthetic-session", "unrelated-private-value", "Callsign Country", "AreaCode");
    }

    @Test
    void joinsOnlyReturnedNamePartsAndPreservesAddressWithoutEmail() {
        var result = parser.parse("BG0TST", response("<call>BG0TST</call><fname>  First </fname>"
            + "<name>Last</name><addr1>12 Example Road</addr1>", ""));
        assertThat(result.profile().recipient()).isEqualTo("First Last");
        assertThat(result.profile().address()).isEqualTo("12 Example Road");
        assertThat(result.profile().country()).isNull();
        assertThat(result.profile().postalCode()).isNull();
        assertThat(result.candidates().candidates()).isEmpty();
        var club = parser.parse("BG0TST", response("<call>BG0TST</call><name>Example Radio Club</name>", ""));
        assertThat(club.profile().recipient()).isEqualTo("Example Radio Club");
    }

    @Test
    void preservesLimitedActualAddressAndReportsSubscriptionRestriction() {
        var result = parser.parse("BG0TST", response("<call>BG0TST</call><addr1>12 Example Road</addr1>",
            "<SubExp>non-subscriber</SubExp><Message>A subscription is required for complete data</Message>"));
        assertThat(result.candidates().candidates()).isEmpty();
        assertThat(result.profile().address()).isEqualTo("12 Example Road");
        assertThat(result.profile().recipient()).isNull();
        assertThat(result.profile().notices()).contains(
            "QRZ XML 订阅权限受限，仅显示本次实际返回的资料；缺失字段不代表对方未提供。",
            "XML 未提供收件名称，请人工补充后保存。");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<name>Example Club</name>", "<attn>c/o Example</attn>",
        "<country>Example Country</country><state>EX</state>", "<addr1> </addr1><addr2/>"})
    void doesNotTreatANameAttentionCountryOrEmptyFieldAsLimitedAddressAccess(String fields) {
        rejected(response("<call>BG0TST</call>" + fields, "<SubExp>non-subscriber</SubExp>"), ACCESS_RESTRICTED);
    }

    @Test
    void keepsIncompleteUnrestrictedFieldsUnknownAndRawAttentionForReview() {
        var profile = parser.parse("BG0TST", response("<call>BG0TST</call><attn>c/o Example</attn>"
            + "<land>Callsign Country</land><AreaCode>555</AreaCode>", "")).profile();
        assertThat(profile.recipient()).isNull();
        assertThat(profile.address()).isNull();
        assertThat(profile.country()).isNull();
        assertThat(profile.phone()).isNull();
        assertThat(profile.rawText()).contains("attn: c/o Example");
        assertThat(profile.notices()).contains("XML 未提供地址第一行，请核对并补充完整邮寄地址。");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<addr1>one</addr1><addr1>two</addr1>",
        "<country xmlns='urn:unexpected'>Example</country>", "<name_fmt><value>Name</value></name_fmt>",
        "<attn>one</attn><attn>two</attn>"})
    void rejectsAmbiguousOrStructuredAddressFields(String fields) {
        rejected(response("<call>BG0TST</call>" + fields, ""), INVALID_RESPONSE);
    }

    @Test
    void rejectsOversizedReviewTextRatherThanTruncatingTheAddress() {
        rejected(response("<call>BG0TST</call><addr1>" + "x".repeat(16_001) + "</addr1>", ""), RESOURCE_LIMIT);
    }

    private void rejected(String xml, QrzEmailParseException.Reason reason) {
        assertThatThrownBy(() -> parser.parse("BG0TST", xml)).isInstanceOfSatisfying(
            QrzEmailParseException.class, error -> assertThat(error.reason()).isEqualTo(reason));
    }

    private static String response(String fields, String status) {
        return "<QRZDatabase xmlns='http://www.qrz.com' version='1.34'><Callsign>" + fields
            + "</Callsign><Session><Key>synthetic-session</Key>" + status + "</Session></QRZDatabase>";
    }
}
