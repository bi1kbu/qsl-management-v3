package com.bi1kbu.qsl.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationEmailVerification;
import com.bi1kbu.qsl.application.CardApplication;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationEmailVerificationEndpointTest {
    private static final String SEND = "/public-applications/email/send";
    private static final String VERIFY = "/public-applications/email/verify";
    private static final String REQUEST = "11111111-1111-4111-8111-111111111111";
    private static final String TOKEN = "A".repeat(43);
    private static final Instant EXPIRY = Instant.parse("2026-11-11T00:10:00Z");
    private final ApplicationEmailVerification service = mock(ApplicationEmailVerification.class);

    @Test
    void sendUsesBodyIdentityAndHalosResolvedAddressAndReturnsOnlyTheExpiry() {
        when(service.send(any(), any(), any(), any(), any(), any()))
            .thenReturn(Mono.just(new ApplicationEmailVerification.ChallengeReceipt(EXPIRY)));
        http(true).post().uri(SEND + "?callsignId=forged&requestId=forged&email=forged@example.invalid")
            .header("X-Forwarded-For", "203.0.113.1").header("Forwarded", "for=203.0.113.2")
            .bodyValue(body(false)).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("expiresAt").isEqualTo(EXPIRY.toString())
            .jsonPath("code").doesNotExist().jsonPath("proof").doesNotExist()
            .jsonPath("email").doesNotExist().jsonPath("progressToken").doesNotExist();
        verify(service).send("instance-a", CardApplication.Kind.QSL, REQUEST, "Visitor@example.invalid", TOKEN, "192.0.2.1");
    }

    @Test
    void verificationUsesTheDecodedCodeAndPreservesTheRequestBinding() {
        when(service.verify(any(), any(), any(), any(), any(), any()))
            .thenReturn(Mono.just(new ApplicationEmailVerification.VerifiedReceipt(TOKEN, EXPIRY)));
        http(true).post().uri(VERIFY + "?callsignId=forged&code=654321&progressToken=forged")
            .bodyValue(body(true)).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("proof").isEqualTo(TOKEN)
            .jsonPath("expiresAt").isEqualTo(EXPIRY.toString()).jsonPath("code").doesNotExist();
        verify(service).verify("instance-a", CardApplication.Kind.QSL, REQUEST, "Visitor@example.invalid", TOKEN, "012345");
    }

    @Test
    void absentResolvedAddressCannotSendEvenWhenForwardedHeadersClaimAnAddress() {
        http(false).post().uri(SEND).header("X-Forwarded-For", "203.0.113.1").bodyValue(body(false))
            .exchange().expectStatus().isEqualTo(503).expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("暂时无法完成邮箱验证，请稍后重试");
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{\"kind\":\"UNKNOWN\"}", "{\"email\":{\"private\":\"PRIVATE_INPUT\"}}", "{\"code\":[\"PRIVATE_CODE\"]}"})
    void invalidJsonAndFieldShapesDoNotReachVerificationOrExposeTheInput(String body) {
        http(true).post().uri(VERIFY).contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("邮箱验证请求格式无效");
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {SEND, VERIFY})
    void missingBodyAndGetCannotSendOrVerify(String route) {
        http(true).post().uri(route).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        http(true).get().uri(route).exchange().expectStatus().isNotFound();
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 429, 503})
    void verificationErrorsKeepTheirStatusAndPrivateResponseHeaders(int status) {
        when(service.verify(any(), any(), any(), any(), any(), any()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.valueOf(status), status == 503 ? "PRIVATE_ERROR" : "验证未完成")));
        var response = http(true).post().uri(VERIFY).bodyValue(body(true)).exchange()
            .expectStatus().isEqualTo(status).expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff");
        if (status == 429) { response.expectHeader().valueEquals("Retry-After", "60"); }
        response.expectBody().jsonPath("message").isEqualTo(status == 503 ? "暂时无法完成邮箱验证，请稍后重试" : "验证未完成");
    }

    @Test
    void unexpectedFailureAndEmptyCompletionNeverBecomeSuccessfulVerification() {
        when(service.verify(any(), any(), any(), any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("PRIVATE_ERROR")));
        http(true).post().uri(VERIFY).bodyValue(body(true)).exchange().expectStatus().isEqualTo(503)
            .expectBody().jsonPath("message").isEqualTo("暂时无法完成邮箱验证，请稍后重试");
        when(service.verify(any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        http(true).post().uri(VERIFY).bodyValue(body(true)).exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Cache-Control", "no-store");
        when(service.send(any(), any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        http(true).post().uri(SEND).bodyValue(body(false)).exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Cache-Control", "no-store");
    }

    private WebTestClient http(boolean source) {
        var builder = WebTestClient.bindToRouterFunction(new ApplicationEmailVerificationEndpoint(service).endpoint());
        if (source) {
            builder.webFilter((exchange, chain) -> chain.filter(exchange.mutate()
                .request(new ServerHttpRequestDecorator(exchange.getRequest()) {
                    @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("192.0.2.1", 40000); }
                }).build()));
        }
        return builder.build();
    }

    private static Map<String, Object> body(boolean code) {
        var result = new java.util.LinkedHashMap<String, Object>(Map.of("callsignId", "instance-a", "kind", "QSL",
            "requestId", REQUEST, "email", "Visitor@example.invalid", "progressToken", TOKEN));
        if (code) { result.put("code", "012345"); }
        return result;
    }
}
