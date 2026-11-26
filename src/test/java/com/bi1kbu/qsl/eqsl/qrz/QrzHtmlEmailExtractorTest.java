package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.ACCESS_RESTRICTED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.INVALID_RESPONSE;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.LOGIN_REQUIRED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.RESOURCE_LIMIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class QrzHtmlEmailExtractorTest {
    private final QrzHtmlEmailExtractor extractor = new QrzHtmlEmailExtractor();

    @Test
    void returnsEveryCandidateAndMergesOccurrencesWithoutChoosingARecipient() {
        var result = extractor.extract("""
            <html><body>
            <h2>个人联系</h2><p>电子卡：station+qsl@example.invalid，请人工核对。</p>
            <h2>QSL manager</h2><p>代理人 <a href="mailto:manager@example.invalid">联系经理</a></p>
            <h2>其他联系</h2><p><a href="mailto:station+qsl@EXAMPLE.INVALID">备用联系</a></p>
            </body></html>
            """);

        assertThat(result.source()).isEqualTo(QrzEmailCandidates.Source.PROVIDED_HTML);
        assertThat(result.outcome()).isEqualTo(QrzEmailCandidates.Outcome.CANDIDATES_FOUND);
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station+qsl@example.invalid", "manager@example.invalid");
        assertThat(result.candidates().getFirst().evidence()).hasSize(2);
        assertThat(result.candidates().getFirst().evidence().getFirst()).satisfies(evidence -> {
            assertThat(evidence.section()).isEqualTo("个人联系");
            assertThat(evidence.originalValue()).isEqualTo("station+qsl@example.invalid");
            assertThat(evidence.context()).isEqualTo("电子卡：station+qsl@example.invalid，请人工核对。");
        });
        assertThat(result.candidates().get(1).evidence()).singleElement().satisfies(evidence -> {
            assertThat(evidence.location()).isEqualTo(QrzEmailCandidates.Location.HTML_MAILTO);
            assertThat(evidence.section()).isEqualTo("QSL manager");
            assertThat(evidence.originalValue()).isEqualTo("mailto:manager@example.invalid");
            assertThat(evidence.context()).contains("代理人", "联系经理");
        });
    }

    @Test
    void keepsTableLabelsAndOriginalWhitespaceInContext() {
        var result = extractor.extract("""
            <table><tr><th>电子邮箱</th><td>发送前\n  请确认 station@example.invalid</td></tr></table>
            """);
        assertThat(result.candidates()).singleElement().satisfies(candidate ->
            assertThat(candidate.evidence()).singleElement().satisfies(evidence -> {
                assertThat(evidence.section()).isEqualTo("电子邮箱");
                assertThat(evidence.context()).contains("发送前\n  请确认 station@example.invalid");
            }));
    }

    @Test
    void decodesHtmlEntitiesAndMailtoRecipientsWithoutTreatingQueryHeadersAsCandidates() {
        var result = extractor.extract("""
            <p>station&#64;example.invalid.</p>
            <p><a href="MAILTO:station+qsl%40example.invalid,manager@example.invalid?cc=copy@example.invalid&amp;body=private">
              联系方式</a></p>
            """);
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid", "station+qsl@example.invalid", "manager@example.invalid");
        assertThat(result.toString()).doesNotContain("copy@example.invalid", "private");
    }

    @Test
    void preservesDistinctLocalPartCaseRatherThanMergingPotentiallyDifferentMailboxes() {
        var result = extractor.extract("<p>Station@example.invalid station@example.invalid</p>");
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("Station@example.invalid", "station@example.invalid");
    }

    @Test
    void ignoresExecutableNonRenderedAndExplicitlyHiddenContent() {
        var result = extractor.extract("""
            <html><head><style>.x { content: 'style@example.invalid'; }</style></head><body>
            <script>var email = 'script@example.invalid';</script>
            <!-- comment@example.invalid -->
            <template>template@example.invalid</template><noscript>noscript@example.invalid</noscript>
            <p hidden>hidden@example.invalid</p><p aria-hidden="true">aria@example.invalid</p>
            <div style="DISPLAY: none !important;"><a href="mailto:display@example.invalid">hidden</a></div>
            <p style="visibility: hidden">visibility@example.invalid</p>
            <p style="opacity: 0">transparent@example.invalid</p>
            <input type="hidden" value="input@example.invalid">
            <p title="attribute@example.invalid">Visible contact: visible@example.invalid</p>
            </body></html>
            """);
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("visible@example.invalid");
    }

    @Test
    void reportsOnlyAbsenceInProvidedContentWithoutClaimingProfileIdentityOrLookupSuccess() {
        var result = extractor.extract("<p>No contact details in this supplied fragment.</p>");
        assertThat(result.outcome()).isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
        assertThat(result.candidates()).isEmpty();
    }

    @Test
    void doesNotInferObfuscatedOrSplitAddresses() {
        var result = extractor.extract("<p>station [at] example [dot] invalid</p>"
            + "<p>station<span>@</span>example.invalid</p>");
        assertThat(result.candidates()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html><title>QRZ Login</title><body><p>Please log in</p></body></html>",
        "<main><form><input type='password'></form><p>support@example.invalid</p></main>",
        "<p>Log in to view email details. support@example.invalid</p>",
        "<p>请先登录。support@example.invalid</p>"})
    void distinguishesLoginRequirementsFromMissingEmail(String html) {
        rejected(html, LOGIN_REQUIRED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html><title>Just a moment...</title><body><p>Please wait</p></body></html>",
        "<main><h1>Access denied</h1><p>support@example.invalid</p></main>",
        "<main><form id='challenge-form'>Verify</form><p>support@example.invalid</p></main>",
        "<main><div class='cf-turnstile'></div><p>support@example.invalid</p></main>"})
    void distinguishesAccessChallengesFromMissingEmail(String html) {
        rejected(html, ACCESS_RESTRICTED);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "not html", "{\"error\":\"failure\"}", "<html><body></body></html>",
        "<QRZDatabase><email>station@example.invalid</email></QRZDatabase>"})
    void rejectsBlankAndNonHtmlResponses(String html) {
        rejected(html, INVALID_RESPONSE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mailto:bad%QQ@example.invalid",
        "mailto:bad%C3%28@example.invalid",
        "mailto:station@example.invalid%0D%0ABcc:other@example.invalid",
        "mailto:station@example.invalid#fragment"})
    void rejectsInvalidEncodingHeaderInjectionAndMalformedUriStructure(String href) {
        rejected("<p><a href='" + href + "'>Email</a></p>", INVALID_RESPONSE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mailto:", "mailto:?subject=Hello", "mailto:?to=other@example.invalid"})
    void keepsValidCandidatesWhenAnotherMailtoHasNoExplicitRecipient(String href) {
        var result = extractor.extract("<p><a href='" + href + "'>Email</a></p>"
            + "<p>station@example.invalid</p>");
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid");
        assertThat(result.notices()).containsExactly("A mailto link without an explicit recipient was skipped");
    }

    @Test
    void reportsInvalidHtmlMailboxItemsWithoutDiscardingOtherCandidates() {
        var result = extractor.extract("<p><a href='mailto:broken,station@example.invalid,'>Contact</a></p>"
            + "<p>bad..dots@example.invalid manager@example.invalid</p>");
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("station@example.invalid", "manager@example.invalid");
        assertThat(result.notices()).containsExactly("An invalid mailbox in a mailto link was skipped",
            "An invalid email-like value in visible text was skipped");
    }

    @Test
    void reportsMalformedItemsEvenWhenNoValidCandidatesRemain() {
        var result = extractor.extract("<p><a href='mailto:bad@@example.invalid'>Contact</a></p>");
        assertThat(result.candidates()).isEmpty();
        assertThat(result.notices()).containsExactly("An invalid mailbox in a mailto link was skipped");
    }

    @Test
    void boundsInputDepthCandidateCountAndContextWithoutReturningPartialCandidates() {
        rejected("<p>" + "x".repeat(QrzHtmlEmailExtractor.MAX_HTML_CHARS) + "</p>", RESOURCE_LIMIT);
        rejected("<div>".repeat(70) + "station@example.invalid" + "</div>".repeat(70), RESOURCE_LIMIT);
        var many = new StringBuilder("<p>");
        for (int index = 0; index <= QrzEmailParsing.MAX_CANDIDATES; index++) {
            many.append("candidate").append(index).append("@example.invalid ");
        }
        rejected(many.append("</p>").toString(), RESOURCE_LIMIT);

        var result = extractor.extract("<p>" + "x ".repeat(1000) + "station@example.invalid"
            + " y".repeat(1000) + "</p>");
        assertThat(result.candidates().getFirst().evidence().getFirst().context())
            .hasSize(QrzEmailParsing.MAX_CONTEXT_CHARS).contains("station@example.invalid");
    }

    @Test
    void doesNotRetainInvalidPrivateValuesInExceptions() {
        assertThatThrownBy(() -> extractor.extract("<p><a href='mailto:private-invalid%00'>Contact</a></p>"))
            .isInstanceOf(QrzEmailParseException.class).hasNoCause().hasMessageNotContaining("private-invalid");
    }

    private void rejected(String html, QrzEmailParseException.Reason reason) {
        assertThatThrownBy(() -> extractor.extract(html)).isInstanceOfSatisfying(
            QrzEmailParseException.class, error -> assertThat(error.reason()).isEqualTo(reason));
    }
}
