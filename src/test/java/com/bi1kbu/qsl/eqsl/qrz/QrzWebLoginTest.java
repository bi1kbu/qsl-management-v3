package com.bi1kbu.qsl.eqsl.qrz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.CookieManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class QrzWebLoginTest {
    private static final String LOGIN = """
        <form id="login-form" action="https://www.qrz.com/login">
        <input type="hidden" name="nojs" value="sample">
        <input type="hidden" name="login_ref" value="sample">
        <input type="hidden" name="target" value="/">
        <input type="hidden" name="flush" value="1">
        </form>
        <script>const options = {'loginTicket': '0123456789abcdef0123456789abcdef'}</script>
        """;
    private final List<String> requests = new ArrayList<>();
    private final List<String> forms = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "text/html; charset=UTF-8"})
    void passwordHandshakeReturnsOnlyAConfirmedQrZSiteCookie(String handshakeType) {
        var login = new QrzWebLogin(cookies -> WebClient.builder()
            .exchangeFunction(request -> exchange(cookies, request, false, handshakeType)).build());
        assertThat(login.cookie("AA1AA", "sample-password").block()).isEqualTo("qz_userid=issued");
        assertThat(requests).containsExactly("/login", "/login-handshake", "/login-handshake", "/login");
        assertThat(forms.get(0)).contains("username=AA1AA", "step=1").doesNotContain("password");
        assertThat(forms.get(1)).contains("step=2", "password=sample-password");
        assertThat(forms.get(2)).contains("target=%2F", "password=sample-password");
    }

    @Test
    void twoFactorStopsBeforeSubmittingTheFinalForm() {
        var login = new QrzWebLogin(cookies -> WebClient.builder()
            .exchangeFunction(request -> exchange(cookies, request, true, "text/html; charset=UTF-8")).build());
        assertThatThrownBy(() -> login.cookie("AA1AA", "sample-password").block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("二次验证");
        assertThat(requests).containsExactly("/login", "/login-handshake", "/login-handshake");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html><body>Verification required</body></html>", "{}", "{\"error\":false} null"})
    void rejectsInvalidHandshakeResponsesBeforeSendingThePassword(String response) {
        var login = new QrzWebLogin(cookies -> WebClient.builder().exchangeFunction(request -> {
            requests.add(request.url().getPath());
            var body = request.method() == HttpMethod.GET ? LOGIN : response;
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "text/html").body(body).build());
        }).build());
        assertThatThrownBy(() -> login.cookie("AA1AA", "sample-password").block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("无法完成 QRZ 网页登录");
        assertThat(requests).containsExactly("/login", "/login-handshake");
    }

    private Mono<ClientResponse> exchange(CookieManager cookies, ClientRequest request, boolean twoFactor,
                                          String handshakeType) {
        assertThat(request.url().getHost()).isEqualTo("www.qrz.com");
        assertThat(request.url().getScheme()).isEqualTo("https");
        String path = request.url().getPath();
        requests.add(path);
        if (request.method() == HttpMethod.GET) {
            return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", "text/html").body(LOGIN).build());
        }
        var body = new MockClientHttpRequest(request.method(), request.url());
        return request.writeTo(body, ExchangeStrategies.withDefaults()).then(Mono.defer(body::getBodyAsString))
            .flatMap(form -> {
                forms.add(form);
                if (path.equals("/login-handshake")) {
                    return Mono.just(ClientResponse.create(HttpStatus.OK).header("Content-Type", handshakeType)
                        .body(form.contains("step=2") && twoFactor ? "{\"error\":false,\"twofactor\":true}" : "{\"error\":false}").build());
                }
                return Mono.fromCallable(() -> {
                    cookies.put(request.url(), Map.of("Set-Cookie", List.of(
                        "qz_userid=issued; Path=/; Secure; HttpOnly", "loginOnly=hidden; Path=/login; Secure")));
                    return ClientResponse.create(HttpStatus.FOUND).header("Location", "/").build();
                });
            });
    }
}
