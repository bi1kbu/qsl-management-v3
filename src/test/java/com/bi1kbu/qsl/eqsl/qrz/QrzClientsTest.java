package com.bi1kbu.qsl.eqsl.qrz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class QrzClientsTest {
    private static final QrzCredentials.Credential XML = new QrzCredentials.Credential("xml-ref", "AA1AA", "p a&ss");
    private static final QrzCredentials.Credential WEB = new QrzCredentials.Credential("web-ref", "", "session=dummy-cookie");

    @Test
    void xmlUsesFixedHttpsPostBodyAndReusesSessionKey() {
        var requests = new ArrayList<ClientRequest>();
        var bodies = new ArrayList<String>();
        var count = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            requests.add(request);
            var output = new MockClientHttpRequest(request.method(), request.url());
            return request.writeTo(output, ExchangeStrategies.withDefaults()).then(Mono.defer(output::getBodyAsString))
                .flatMap(body -> {
                    bodies.add(body);
                    return Mono.just(xml(count.getAndIncrement() == 0 ? session("key-1") : lookup("AA1AA", "key-1")));
                });
        };
        var client = new QrzXmlClient(exchange);
        assertThat(client.lookup("AA1AA", XML).block().candidates().candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("radio@example.test");
        client.lookup("AA1AA", XML).block();
        assertThat(requests).hasSize(3).allSatisfy(request -> {
            assertThat(request.method()).isEqualTo(HttpMethod.POST);
            assertThat(request.url().toString()).isEqualTo(QrzHttp.XML_URL);
            assertThat(request.headers().getFirst("Cookie")).isNull();
        });
        assertThat(bodies.getFirst()).contains("username=AA1AA", "password=p+a%26ss", "agent=QSL-Management%2F3.0");
        assertThat(bodies.subList(1, 3)).allSatisfy(body -> assertThat(body).contains("s=key-1", "callsign=AA1AA").doesNotContain("password"));
    }

    @Test
    void xmlReturnsAnAddressWithoutEmailFromTheSameAuthenticatedLookup() {
        var count = new AtomicInteger();
        var client = new QrzXmlClient(request -> Mono.just(xml(count.getAndIncrement() == 0
            ? session("synthetic-key")
            : session("synthetic-key").replace("</QRZDatabase>",
                "<Callsign><call>AA1AA</call><name>Example Club</name><addr1>12 Example Road</addr1>"
                    + "<country>Example Country</country></Callsign></QRZDatabase>"))));
        var result = client.lookup("AA1AA", XML).block();
        assertThat(result.candidates().candidates()).isEmpty();
        assertThat(result.profile().recipient()).isEqualTo("Example Club");
        assertThat(result.profile().address()).isEqualTo("12 Example Road");
        assertThat(result.profile().country()).isEqualTo("Example Country");
        assertThat(result.profile().rawText()).doesNotContain("synthetic-key");
        assertThat(count.get()).isEqualTo(2);
    }

    @Test
    void explicitSessionTimeoutRelogsOnlyOnce() {
        var count = new AtomicInteger();
        var client = new QrzXmlClient(request -> Mono.just(xml(switch (count.getAndIncrement()) {
            case 0 -> session("old-key");
            case 1 -> error("Session Timeout");
            case 2 -> session("new-key");
            default -> lookup("AA1AA", "new-key");
        })));
        assertThat(client.lookup("AA1AA", XML).block().candidates().candidates()).hasSize(1);
        assertThat(count.get()).isEqualTo(4);
        count.set(0);
        var expiredAgain = new QrzXmlClient(request -> Mono.just(xml(count.getAndIncrement() % 2 == 0
            ? session("key") : error("Session Timeout"))));
        failure(() -> expiredAgain.lookup("AA1AA", XML).block(), "会话");
        assertThat(count.get()).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"password incorrect", "Invalid session key", "Connection refused", "Not found: AA1AA"})
    void otherXmlErrorsDoNotTriggerAutomaticLogin(String message) {
        var count = new AtomicInteger();
        var client = new QrzXmlClient(request -> Mono.just(xml(count.getAndIncrement() == 0
            ? session("key") : error(message))));
        failure(() -> client.lookup("AA1AA", XML).block(), "QRZ");
        assertThat(count.get()).isEqualTo(2);
    }

    @Test
    void authenticatedXmlMissingCallsignCanBeSkippedByABatch() {
        var count = new AtomicInteger();
        var client = new QrzXmlClient(request -> Mono.just(xml(count.getAndIncrement() == 0
            ? session("key") : session("key").replace("</Session>", "<Error>Not found: aa1aa</Error></Session>"))));
        assertThatThrownBy(() -> client.lookup("AA1AA", XML).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(count.get()).isEqualTo(2);
    }

    @Test
    void mismatchedCallsignAndUnsafeXmlAreRejectedWithoutExposingInput() {
        var count = new AtomicInteger();
        var client = new QrzXmlClient(request -> Mono.just(xml(count.getAndIncrement() == 0
            ? session("private-key") : lookup("BB2BB", "private-key"))));
        failure(() -> client.lookup("AA1AA", XML).block(), "无法确认");
        var dtd = new QrzXmlClient(request -> Mono.just(xml("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///x'>]><x>&e;</x>")));
        failure(() -> dtd.lookup("AA1AA", XML).block(), "无法确认");
    }

    @Test
    void replacedCredentialUsesItsOwnSessionAndForgettingRequiresNewLogin() {
        var logins = new AtomicInteger();
        ExchangeFunction exchange = request -> {
            var body = new MockClientHttpRequest(request.method(), request.url());
            return request.writeTo(body, ExchangeStrategies.withDefaults()).then(Mono.defer(body::getBodyAsString)).map(form -> {
                if (form.contains("username=")) { logins.incrementAndGet(); return xml(session("key")); }
                return xml(lookup("AA1AA", "key"));
            });
        };
        var client = new QrzXmlClient(exchange);
        client.lookup("AA1AA", XML).block();
        client.lookup("AA1AA", new QrzCredentials.Credential("another-ref", "AA1AA", "other-password")).block();
        client.forget(XML.reference);
        client.lookup("AA1AA", XML).block();
        assertThat(logins.get()).isEqualTo(3);
    }

    @Test
    void webSendsCookieOnlyToFixedProfileAndExtractsProfileEvidenceWithoutFooterMailboxes() {
        var requests = new ArrayList<ClientRequest>();
        String html = "<html><body><h1>AA1AA/P - Callsign</h1><div id='csdata'>QSL: radio@example.test</div>"
            + "<div id='t_bio'><p>Manager: <a href='mailto:manager@example.test'>mail</a></p></div>"
            + "<footer>support@example.test</footer></body></html>";
        var client = new QrzWebClient(request -> { requests.add(request); return Mono.just(html(html)); });
        var result = client.lookup("AA1AA/P", WEB).block();
        assertThat(result.candidates().candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactlyInAnyOrder("radio@example.test", "manager@example.test");
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().url().getHost()).isEqualTo("www.qrz.com");
        assertThat(requests.getFirst().url().getRawPath()).isEqualTo("/db/AA1AA%2FP");
        assertThat(requests.getFirst().headers().getFirst("Cookie")).isEqualTo(WEB.value);
        assertThat(result.candidates().candidates().getFirst().evidence().getFirst().context()).contains("QSL");
    }

    @ParameterizedTest
    @ValueSource(strings = {"csignm", "csignmg", "csigns"})
    void webRecognizesProfileCallsignAcrossQrzDisplayClasses(String callsignClass) {
        String body = """
            <html><head><title>AA1AA/P - Callsign Lookup</title></head><body>
            <table><tr><td id="csdata"><span class="%s hamcall">AA1AA/P</span>
                <div>Email: <a href="mailto:radio@example.test">radio@example.test</a></div></td></tr></table>
            <div id="t_bio">QSL via direct mail</div><footer>support@example.test</footer>
            </body></html>
            """.formatted(callsignClass);
        var client = new QrzWebClient(request -> Mono.just(html(body)));

        assertThat(client.lookup("AA1AA/P", WEB).block().candidates().candidates())
            .extracting(QrzEmailCandidates.Candidate::address).containsExactly("radio@example.test");
    }

    @Test
    void webReportsProfileEmailThatMustBeRevealedByHovering() {
        String body = """
            <html><body><div id="csdata"><span class="csignm hamcall">AA1AA</span>
            <div>Email: <span onmouseover="showEmail(this)">Use mouse to view..</span></div></div>
            </body></html>
            """;
        var client = new QrzWebClient(request -> Mono.just(html(body)));

        var result = client.lookup("AA1AA", WEB).block();
        assertThat(result.candidates().candidates()).isEmpty();
        assertThat(result.candidates().notices()).singleElement().asString().contains("悬停");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<h1>AA1AA</h1><div id='csdata'><span class='csignm hamcall'>BB2BB</span></div>",
        "<h1>AA1AA</h1><div id='csdata'><span class='csignmg hamcall'>BB2BB</span></div>",
        "<h1>AA1AA</h1><div id='csdata'><span class='csigns hamcall'>BB2BB</span></div>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA/P</span></div>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA</span><span class='csignm hamcall'>BB2BB</span></div>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA</span><span class='csignmg hamcall'>AA1AA</span></div>",
        "<div id='csdata'><span class='csignm hamcall' hidden>AA1AA</span></div>",
        "<div id='csdata'></div><footer><span class='csignm hamcall'>AA1AA</span></footer>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA</span></div><div id='csdata'>BB2BB</div>"})
    void webRejectsUnverifiedOrAmbiguousCurrentProfile(String body) {
        var client = new QrzWebClient(request -> Mono.just(html(
            "<html><body>" + body + "<div id='t_bio'>radio@example.test</div></body></html>")));
        failure(() -> client.lookup("AA1AA", WEB).block(), "页面主体呼号");
    }

    @Test
    void webReportsNoSearchResultsForTheRequestedCallsign() {
        String body = """
            <html><head><title>QRZ Callsign Database Search by QRZ Ham Radio</title></head><body>
            <table><tr><td id="qrzcenter"><div><div>
              <p>The search for <b style="color:red">"BI1UO"</b> produced no results.</p>
              <p>Please note that you must be <b>logged in</b> to access most search features.</p>
            </div></div></td></tr></table>
            </body></html>
            """;
        var client = new QrzWebClient(request -> Mono.just(html(body)));

        assertThatThrownBy(() -> client.lookup("BI1UO", WEB).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                assertThat(error.getReason()).isEqualTo("QRZ 未找到呼号 BI1UO，请核对呼号。");
            });
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<div id='qrzcenter'><p>The search for <b>\"BI1UO/P\"</b> produced no results.</p></div>",
        "<div id='qrzcenter'><p>Page 1 of 1, of 1 match for: BI1UO</p></div>",
        "<footer><p>The search for <b>\"BI1UO\"</b> produced no results.</p></footer>",
        "<div id='qrzcenter'><p hidden>The search for <b>\"BI1UO\"</b> produced no results.</p><p>Search</p></div>"})
    void webDoesNotReportNotFoundWithoutTheRequestedNoResultMessage(String body) {
        var client = new QrzWebClient(request -> Mono.just(html(
            "<html><head><title>QRZ Callsign Database Search by QRZ Ham Radio</title></head><body>"
                + body + "</body></html>")));

        failure(() -> client.lookup("BI1UO", WEB).block(), "页面主体呼号");
    }

    @Test
    void currentProfileWithRestrictedEmailRequiresLogin() {
        String body = """
            <html><body><div id="csdata"><span class="csignm hamcall">AA1AA</span>
            <div>Email: <a href="/login/">Login</a> required to view</div></div>
            </body></html>
            """;
        var client = new QrzWebClient(request -> Mono.just(html(body)));
        assertThatThrownBy(() -> client.lookup("AA1AA", WEB).block())
            .isInstanceOf(QrzHttp.WebSessionExpired.class);
    }

    @Test
    void onlyLoginSignalsExpireTheCookieAndRedirectsAreNeverFollowed() {
        var login = new QrzWebClient(request -> Mono.just(html("<html><body><h1>Login</h1><input type='password'></body></html>")));
        assertThatThrownBy(() -> login.lookup("AA1AA", WEB).block()).isInstanceOf(QrzHttp.WebSessionExpired.class);

        var count = new AtomicInteger();
        var redirect = new QrzWebClient(request -> {
            count.incrementAndGet();
            return Mono.just(ClientResponse.create(HttpStatus.FOUND).header("Location", "/login?from=db").build());
        });
        assertThatThrownBy(() -> redirect.lookup("AA1AA", WEB).block()).isInstanceOf(QrzHttp.WebSessionExpired.class);
        assertThat(count.get()).isEqualTo(1);

        var empty = new QrzWebClient(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
            .header("Content-Type", "text/html").build()));
        assertThatThrownBy(() -> empty.lookup("AA1AA", WEB).block()).hasMessageContaining("空响应")
            .isNotInstanceOf(QrzHttp.WebSessionExpired.class);

        var otherHost = new QrzWebClient(request -> Mono.just(ClientResponse.create(HttpStatus.FOUND)
            .header("Location", "https://other.example.test/login").build()));
        assertThatThrownBy(() -> otherHost.lookup("AA1AA", WEB).block()).hasMessageContaining("跳转")
            .isNotInstanceOf(QrzHttp.WebSessionExpired.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<h1>BB2BB</h1><div id='bio'>radio@example.test</div>",
        "<h1>AA1AA</h1><p>radio@example.test</p>",
        "<h1>AA1AA</h1><h1>BB2BB</h1><div id='bio'>radio@example.test</div>",
        "<h1 style='display:none'>AA1AA</h1><div id='bio'>radio@example.test</div>",
        "<h1>Login</h1><input type='password'><div id='bio'>radio@example.test</div>",
        "<h1>AA1AA</h1><form id='challenge-form'></form><div id='bio'>radio@example.test</div>"})
    void unverifiedProfileLoginAndChallengePagesAreFailuresNotEmptyResults(String body) {
        var client = new QrzWebClient(request -> Mono.just(html("<html><body>" + body + "</body></html>")));
        failure(() -> client.lookup("AA1AA", WEB).block(), "QRZ");
    }

    @Test
    void verifiedProfileWithoutEmailHasExplicitEmptyCandidates() {
        var client = new QrzWebClient(request -> {
            assertThat(request.headers().getFirst("Cookie")).isNull();
            return Mono.just(html("<html><body><h1>AA1AA</h1>"
                + "<div id='bio'>QSL via bureau only</div></body></html>"));
        });
        assertThat(client.lookup("AA1AA", new QrzCredentials.Credential(null, null, null)).block().candidates().outcome())
            .isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
    }

    @Test
    void webReadsAddressAndEmailFromTheSameIdentifiedResponse() {
        var requests = new AtomicInteger();
        String body = """
            <html><body><div id="csdata"><span class="csignmg hamcall">AA1AA</span>
            <p class="m0" style="color: #666; font-weight: normal; font-size: 17px">Example Trustee<br>
            <span style="color: black; font-weight: bold">Example Radio Club</span>
            <span class="csgnl none">, AA1AA</span><br/>10 Example Street<br/>Example City 00123<br/>Example Country</p>
            <div>Email: <a href="mailto:radio@example.test">radio@example.test</a></div></div>
            <div id="t_bio">Send to another person's address instead.</div></body></html>
            """;
        var client = new QrzWebClient(request -> { requests.incrementAndGet(); return Mono.just(html(body)); });

        var result = client.lookup("AA1AA", WEB).block();

        assertThat(requests.get()).isEqualTo(1);
        assertThat(result.candidates().candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactly("radio@example.test");
        assertThat(result.profile().recipient()).isEqualTo("Example Radio Club");
        assertThat(result.profile().address()).isEqualTo("Example Trustee\n10 Example Street\nExample City 00123\nExample Country");
        assertThat(result.profile().rawText()).doesNotContain("AA1AA", "another person's");
        assertThat(result.profile().postalCode()).isNull();
    }

    @Test
    void missingEmailDoesNotDiscardAnAvailableAddressForHumanReview() {
        var client = new QrzWebClient(request -> Mono.just(html("""
            <html><body><div id="csdata"><span class="hamcall">AA1AA</span>
            <p class="m0" style="font-size:17px"><span style="font-weight:bold">Example Operator</span>
            <br/>10 Example Street</p></div></body></html>
            """)));

        var result = client.lookup("AA1AA", WEB).block();

        assertThat(result.candidates().outcome()).isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
        assertThat(result.profile().recipient()).isEqualTo("Example Operator");
        assertThat(result.profile().address()).isEqualTo("10 Example Street");
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 401, 403, 429, 500})
    void httpErrorsAndRedirectsStopWithoutSendingAnotherRequest(int status) {
        var count = new AtomicInteger();
        var client = new QrzWebClient(request -> {
            count.incrementAndGet();
            return Mono.just(ClientResponse.create(HttpStatus.valueOf(status))
                .header("Location", "https://other.example.test/cookie").body("dummy-cookie").build());
        });
        failure(() -> client.lookup("AA1AA", WEB).block(), "QRZ");
        assertThat(count.get()).isEqualTo(1);
    }

    @Test
    void contentTypeByteLimitMalformedEncodingAndTransportCausesAreSanitized() {
        var wrongType = new QrzWebClient(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
            .header("Content-Type", "application/json").body("dummy-cookie").build()));
        failure(() -> wrongType.lookup("AA1AA", WEB).block(), "内容类型");
        var oversized = new QrzWebClient(request -> Mono.just(html("x".repeat(2 * 1024 * 1024 + 1))));
        failure(() -> oversized.lookup("AA1AA", WEB).block(), "上限");
        var invalidBytes = new QrzWebClient(request -> Mono.just(ClientResponse.create(HttpStatus.OK)
            .header("Content-Type", "text/html;charset=UTF-8").body(Flux.just(DefaultDataBufferFactory.sharedInstance
                .wrap(new byte[] {(byte) 0xc3, 0x28}))).build()));
        failure(() -> invalidBytes.lookup("AA1AA", WEB).block(), "编码");
        var unavailable = new QrzWebClient(request -> Mono.error(new IllegalStateException("dummy-cookie private-key")));
        failure(() -> unavailable.lookup("AA1AA", WEB).block(), "网络");
    }

    private static ClientResponse xml(String content) {
        return ClientResponse.create(HttpStatus.OK).header("Content-Type", MediaType.APPLICATION_XML_VALUE).body(content).build();
    }
    private static ClientResponse html(String content) {
        return ClientResponse.create(HttpStatus.OK).header("Content-Type", "text/html;charset=UTF-8").body(content).build();
    }
    private static String session(String key) { return "<QRZDatabase version='1.34'><Session><Key>" + key + "</Key></Session></QRZDatabase>"; }
    private static String error(String error) { return "<QRZDatabase version='1.34'><Session><Error>" + error + "</Error></Session></QRZDatabase>"; }
    private static String lookup(String call, String key) {
        return "<QRZDatabase version='1.34'><Session><Key>" + key + "</Key></Session>"
            + "<Callsign><call>" + call + "</call><email>radio@example.test</email></Callsign></QRZDatabase>";
    }
    private static void failure(Runnable action, String message) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(502);
            assertThat(error.getReason()).contains(message).doesNotContain("dummy-cookie", "private-key");
            assertThat(error.getCause()).isNull();
        });
    }
}
