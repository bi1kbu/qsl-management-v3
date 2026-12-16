package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.net.InetSocketAddress;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

class ApplicationPublicRateLimitFilterTest {
    private static final String BASE = "/apis/api.qsl.halo.run/v1alpha1/";
    private final ApplicationPublicRateLimits limits = new ApplicationPublicRateLimits(RateLimiterRegistry.ofDefaults());
    private final ApplicationPublicRateLimitFilter filter = new ApplicationPublicRateLimitFilter(limits);

    @Test
    void newRequestsAndCorrectionsShareFiveWritesWhenTheResolvedAddressIsTheSame() {
        for (int i = 0; i < 5; i++) {
            assertThat(run(i % 2 == 0 ? "public-applications/submit" : "application-correction/submit",
                "192.0.2.1", "198.51.100." + i).getResponse().getStatusCode().value()).isEqualTo(204);
        }
        var rejected = run("public-applications/submit", "192.0.2.1", "203.0.113.10");
        assertThat(rejected.getResponse().getStatusCode().value()).isEqualTo(429);
        assertThat(rejected.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(rejected.getResponse().getBodyAsString().block()).contains("请求过于频繁");
        assertThat(run("application-correction/submit", "192.0.2.2", null).getResponse().getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void readsShareThirtyRequestsWithoutSpendingWriteBudgetOrBlockingConsole() {
        for (int i = 0; i < 30; i++) {
            assertThat(run(i % 2 == 0 ? "public-applications/qsos" : "application-progress/view",
                "192.0.2.1", null).getResponse().getStatusCode().value()).isEqualTo(204);
        }
        assertThat(run("application-correction/view", "192.0.2.1", null).getResponse().getStatusCode().value()).isEqualTo(429);
        assertThat(run("public-applications/online-callsign", "192.0.2.1", null).getResponse().getStatusCode().value()).isEqualTo(429);
        assertThat(run("public-applications/submit", "192.0.2.1", null).getResponse().getStatusCode().value()).isEqualTo(204);
        assertThat(run("instances/a/applications/b/approve", "192.0.2.1", null).getResponse().getStatusCode().value()).isEqualTo(204);
    }

    @Test
    void absentResolvedAddressFailsClosedInsteadOfParsingHeadersAgain() {
        var response = run("public-applications/entry", null, "203.0.113.1").getResponse();
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getHeaders().getFirst("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(response.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getBodyAsString().block()).doesNotContain("203.0.113.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"public-applications/%73ubmit", "%70ublic-applications/submit", "public-applications/submit;ignored=1"})
    void anEquivalentRouterPathCannotBypassTheSharedWriteBudget(String route) {
        var router = RouterFunctions.route().POST(BASE + "public-applications/submit",
            request -> ServerResponse.noContent().build()).build();
        var http = WebTestClient.bindToRouterFunction(router).webFilter((exchange, chain) ->
            chain.filter(exchange.mutate().request(new ServerHttpRequestDecorator(exchange.getRequest()) {
                @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("192.0.2.1", 40000); }
            }).build()), filter).build();
        for (int i = 0; i < 5; i++) {
            http.post().uri(BASE + "public-applications/submit").exchange().expectStatus().isNoContent();
        }

        http.post().uri(URI.create(BASE + route)).exchange().expectStatus().isEqualTo(429)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Retry-After", "60");
    }

    @Test
    void verificationSharesTheReadBudgetAndAnUnknownResolvedAddressNeverReachesTheHandler() {
        for (int i = 0; i < 30; i++) { run("public-applications/entry", "192.0.2.1", null); }
        assertThat(run("public-applications/email/verify", "192.0.2.1", "203.0.113.1")
            .getResponse().getStatusCode().value()).isEqualTo(429);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(BASE + "public-applications/submit")
            .remoteAddress(InetSocketAddress.createUnresolved("unresolved.example.invalid", 40000))
            .header("Forwarded", "for=203.0.113.1").build());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        filter.filter(exchange, next -> { calls.incrementAndGet(); return Mono.empty(); }).block();
        assertThat(exchange.getResponse().getStatusCode().value()).isEqualTo(503);
        assertThat(calls).hasValue(0);
    }

    private MockServerWebExchange run(String route, String source, String forwarded) {
        var builder = MockServerHttpRequest.post(BASE + route);
        if (source != null) { builder.remoteAddress(new InetSocketAddress(source, 40000)); }
        if (forwarded != null) { builder.header("X-Forwarded-For", forwarded); }
        var exchange = MockServerWebExchange.from(builder.build());
        filter.filter(exchange, next -> { next.getResponse().setStatusCode(HttpStatus.NO_CONTENT); return Mono.empty(); }).block();
        return exchange;
    }

    @Test
    void receiptNumberRoutesShareExistingReadAndWriteBudgetsWithoutChangingTokenRoutes() {
        for (int i = 0; i < 30; i++) {
            var route = switch (i % 4) {
                case 0 -> "receipt/entry";
                case 1 -> "receipt/lookup";
                case 2 -> "public-applications/entry";
                default -> "application-progress/view";
            };
            assertThat(run(route, "192.0.2.9", null).getResponse().getStatusCode().value()).isEqualTo(204);
        }
        for (var route : java.util.List.of("receipt/entry", "receipt/lookup")) {
            assertThat(run(route, "192.0.2.9", null).getResponse().getStatusCode().value()).isEqualTo(429);
        }
        for (int i = 0; i < 5; i++) {
            assertThat(run(i % 2 == 0 ? "receipt/confirm-by-number" : "public-applications/submit", "192.0.2.9", null)
                .getResponse().getStatusCode().value()).isEqualTo(204);
        }
        for (var route : java.util.List.of("receipt/confirm-by-number", "public-applications/submit")) {
            assertThat(run(route, "192.0.2.9", null).getResponse().getStatusCode().value()).isEqualTo(429);
        }
        assertThat(run("receipt/lookup", null, "192.0.2.9").getResponse().getStatusCode().value()).isEqualTo(503);
        assertThat(run("receipt/view", "192.0.2.9", null).getResponse().getStatusCode().value()).isEqualTo(204);
        assertThat(run("receipt/confirm", "192.0.2.9", null).getResponse().getStatusCode().value()).isEqualTo(204);
    }
}
