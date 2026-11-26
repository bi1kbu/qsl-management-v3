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
        assertThat(client.lookup("AA1AA", XML).block().candidates()).extracting(QrzEmailCandidates.Candidate::address)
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
    void explicitSessionTimeoutRelogsOnlyOnce() {
        var count = new AtomicInteger();
        var client = new QrzXmlClient(request -> Mono.just(xml(switch (count.getAndIncrement()) {
            case 0 -> session("old-key");
            case 1 -> error("Session Timeout");
            case 2 -> session("new-key");
            default -> lookup("AA1AA", "new-key");
        })));
        assertThat(client.lookup("AA1AA", XML).block().candidates()).hasSize(1);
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
        assertThat(result.candidates()).extracting(QrzEmailCandidates.Candidate::address)
            .containsExactlyInAnyOrder("radio@example.test", "manager@example.test");
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().url().getHost()).isEqualTo("www.qrz.com");
        assertThat(requests.getFirst().url().getRawPath()).isEqualTo("/db/AA1AA%2FP");
        assertThat(requests.getFirst().headers().getFirst("Cookie")).isEqualTo(WEB.value);
        assertThat(result.candidates().getFirst().evidence().getFirst().context()).contains("QSL");
    }

    @Test
    void webRecognizesCurrentProfileWithoutH1AndReadsItsExplicitEmail() {
        String body = """
            <html><head><title>AA1AA/P - Callsign Lookup</title></head><body>
            <div id="csdata"><span class="csignm hamcall">AA1AA/P</span>
                <div>Email: <a href="mailto:radio@example.test">radio@example.test</a></div></div>
            <div id="t_bio">QSL via direct mail</div><footer>support@example.test</footer>
            </body></html>
            """;
        var client = new QrzWebClient(request -> Mono.just(html(body)));

        assertThat(client.lookup("AA1AA/P", WEB).block().candidates())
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
        assertThat(result.candidates()).isEmpty();
        assertThat(result.notices()).singleElement().asString().contains("悬停");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "<h1>AA1AA</h1><div id='csdata'><span class='csignm hamcall'>BB2BB</span></div>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA/P</span></div>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA</span><span class='csignm hamcall'>BB2BB</span></div>",
        "<div id='csdata'><span class='csignm hamcall' hidden>AA1AA</span></div>",
        "<div id='csdata'></div><footer><span class='csignm hamcall'>AA1AA</span></footer>",
        "<div id='csdata'><span class='csignm hamcall'>AA1AA</span></div><div id='csdata'>BB2BB</div>"})
    void webRejectsUnverifiedOrAmbiguousCurrentProfile(String body) {
        var client = new QrzWebClient(request -> Mono.just(html(
            "<html><body>" + body + "<div id='t_bio'>radio@example.test</div></body></html>")));
        failure(() -> client.lookup("AA1AA", WEB).block(), "页面主体呼号");
    }

    @Test
    void currentProfileWithRestrictedEmailRequiresLogin() {
        String body = """
            <html><body><div id="csdata"><span class="csignm hamcall">AA1AA</span>
            <div>Email: <a href="/login/">Login</a> required to view</div></div>
            </body></html>
            """;
        var client = new QrzWebClient(request -> Mono.just(html(body)));
        failure(() -> client.lookup("AA1AA", WEB).block(), "要求登录");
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
        assertThat(client.lookup("AA1AA", new QrzCredentials.Credential(null, null, null)).block().outcome())
            .isEqualTo(QrzEmailCandidates.Outcome.NO_EMAIL_IN_CONTENT);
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
