package com.bi1kbu.qsl.eqsl.qrz;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.client.ClientResponse;
import reactor.core.publisher.Mono;

class QrzQmailTest {
    private static final String EMAIL = "radio+qsl@example.test";

    @Test
    void readsTheFixedLiteralWithReversedDecimalLength() {
        assertThat(QrzQmail.decode("<script>var qmail='" + encode(EMAIL) + "';</script>")).contains(EMAIL);
        assertThat(QrzQmail.decode("<script>var qmail=\"" + encode(EMAIL) + "\";</script>")).contains(EMAIL);
    }

    @Test
    void skipsAmbiguousOrInvalidValues() {
        String script = "<script>var qmail='" + encode(EMAIL) + "';</script>";
        assertThat(QrzQmail.decode(script + script)).isEmpty();
        assertThat(QrzQmail.decode(script + "<script>var qmail = otherValue();</script>")).isEmpty();
        assertThat(QrzQmail.decode("<script>var qmail='a!452';</script>")).isEmpty();
        assertThat(QrzQmail.decode("<script>var qmail='" + encode("invalid") + "';</script>")).isEmpty();
    }

    @Test
    void skipsBiographyAndExternalScriptValues() {
        String declaration = "var qmail='" + encode(EMAIL) + "';";
        assertThat(QrzQmail.decode("<div id='t_bio'><script>" + declaration + "</script></div>")).isEmpty();
        assertThat(QrzQmail.decode("<script src='elsewhere.js'>" + declaration + "</script>")).isEmpty();
    }

    @Test
    void addsProfileEvidenceToExistingCandidatesOnlyWithAConfiguredSession() {
        String body = """
            <html><body><div id="csdata"><span class="csignm hamcall">AA1AA</span>
            <div>Email: <span id="qem" onmouseover="showqem()">Use mouse to view..</span></div></div>
            <div id="t_bio"><a href="mailto:%s">%s</a></div>
            <script>var qmail='%s';</script></body></html>
            """.formatted(EMAIL, EMAIL, encode(EMAIL));
        var client = new QrzWebClient(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
            .header(HttpHeaders.CONTENT_TYPE, "text/html").body(body).build()));

        var signedIn = client.lookup("AA1AA", new QrzCredentials.Credential("ref", null, "login=synthetic")).block();
        assertThat(signedIn.candidates().candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.address()).isEqualTo(EMAIL);
            assertThat(candidate.evidence()).extracting(QrzEmailCandidates.Evidence::location).containsExactly(
                QrzEmailCandidates.Location.HTML_MAILTO, QrzEmailCandidates.Location.HTML_VISIBLE_TEXT,
                QrzEmailCandidates.Location.HTML_QRZ_QMAIL);
        });
        assertThat(signedIn.candidates().notices()).isEmpty();

        var publicResult = client.lookup("AA1AA", new QrzCredentials.Credential(null, null, null)).block();
        assertThat(publicResult.candidates().candidates()).singleElement().satisfies(candidate ->
            assertThat(candidate.evidence()).extracting(QrzEmailCandidates.Evidence::location)
                .containsExactly(QrzEmailCandidates.Location.HTML_MAILTO, QrzEmailCandidates.Location.HTML_VISIBLE_TEXT));
        assertThat(publicResult.candidates().notices()).singleElement().asString().contains("悬停");
    }

    private static String encode(String address) {
        var value = new StringBuilder();
        for (int index = address.length() - 1; index >= 0; index--) {
            value.append('x').append(address.charAt(index));
        }
        return value.append('!').append(new StringBuilder(Integer.toString(address.length())).reverse()).toString();
    }
}
