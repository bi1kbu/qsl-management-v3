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

class QrzXmlEmailParserTest {
    private final QrzXmlEmailParser parser = new QrzXmlEmailParser();

    @Test
    void extractsOnlyTheRequestedCallsignEmailWithOriginalFieldEvidence() {
        var result = parser.parse(" bg0tst ", response(
            "<call>BG0TST</call><email>  station+qsl@example.invalid  </email>"
                + "<unknown><email>other@example.invalid</email></unknown>", ""));

        assertThat(result.source()).isEqualTo(QrzEmailCandidates.Source.OFFICIAL_XML);
        assertThat(result.outcome()).isEqualTo(QrzEmailCandidates.Outcome.CANDIDATES_FOUND);
        assertThat(result.candidates()).singleElement().satisfies(candidate -> {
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
        var result = parser.parse("BG0TST", """
            <q:QRZDatabase xmlns:q="http://www.qrz.com" version="1.34">
              <q:Session><q:Count>1</q:Count><q:Key>synthetic-session</q:Key></q:Session>
              <q:Callsign><q:email>station@example.invalid</q:email><q:call>BG0TST</q:call></q:Callsign>
            </q:QRZDatabase>
            """);
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<email/>", "<email> </email>"})
    void distinguishesAnAbsentEmailFromAnInvalidLookup(String field) {
        var result = parser.parse("BG0TST", response("<call>BG0TST</call>" + field, ""));
        assertThat(result.outcome()).isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
        assertThat(result.candidates()).isEmpty();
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
        var result = parser.parse("BG0TST", response(
            "<call>BG0TST</call><email>station@example.invalid</email>",
            "<SubExp>non-subscriber</SubExp><Message>A subscription is required for complete data</Message>"));
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid");
        assertThat(result.notices()).containsExactly("A subscription is required for complete data",
            "QRZ indicated limited subscription access");
        assertThat(result.notices().toString()).doesNotContain("synthetic-session");
    }

    @Test
    void keepsNonErrorNoticesWithoutClaimingTheyAreFailures() {
        var result = parser.parse("BG0TST", response("<call>BG0TST</call>", "<Message>Service notice</Message>"));
        assertThat(result.outcome()).isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
        assertThat(result.notices()).containsExactly("Service notice");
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
        assertThat(parser.parse("BG0TST", xml).candidates()).extracting(QrzEmailCandidates.Candidate::address)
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
        rejected(" ".repeat(QrzXmlEmailParser.MAX_XML_CHARS) + "<QRZDatabase/>", RESOURCE_LIMIT);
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

    private void rejected(String xml, QrzEmailParseException.Reason reason) {
        assertThatThrownBy(() -> parser.parse("BG0TST", xml)).isInstanceOfSatisfying(
            QrzEmailParseException.class, error -> assertThat(error.reason()).isEqualTo(reason));
    }

    private static String response(String fields, String status) {
        return "<QRZDatabase xmlns='http://www.qrz.com' version='1.34'><Callsign>" + fields
            + "</Callsign><Session><Key>synthetic-session</Key>" + status + "</Session></QRZDatabase>";
    }
}
