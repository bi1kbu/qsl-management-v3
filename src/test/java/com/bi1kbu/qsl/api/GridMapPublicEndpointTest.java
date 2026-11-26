package com.bi1kbu.qsl.api;

import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.callsign.GridMapQueryService;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class GridMapPublicEndpointTest {
    private final GridMapQueryService queries = mock(GridMapQueryService.class);
    private final GridMapPublicEndpoint endpoint = new GridMapPublicEndpoint(queries);

    @AfterEach
    void closeLimits() { endpoint.stop(); }

    @Test
    void anonymousGetPassesOnlyTheSelectorAndReturnsTheVersionedProjection() {
        when(queries.query("bi1kbu")).thenReturn(Mono.just(view()));
        http(true).get().uri("/public-grid-map?callsign=bi1kbu&callsignId=ignored&address=ignored")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectBody().jsonPath("schemaVersion").isEqualTo(1).jsonPath("totalRecords").isEqualTo(2)
            .jsonPath("items[0].callSigns").isEmpty().jsonPath("callsignId").doesNotExist();
        verify(queries).query("bi1kbu");
    }

    @Test
    void missingSourceFailsWithoutTrustingClientForwardingHeadersOrRunningAQuery() {
        http(false).get().uri("/public-grid-map").header("X-Forwarded-For", "192.0.2.1")
            .exchange().expectStatus().isEqualTo(503);
        verifyNoInteractions(queries);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/public-grid-map", "/public-grid-map;other=1", "/%70ublic-grid-map"})
    void equivalentRoutesShareTheMapBudgetWithoutConsumingApplicationQueries(String route) {
        var application = new ApplicationPublicRateLimits(RateLimiterRegistry.ofDefaults());
        for (int i = 0; i < 30; i++) { application.requireQuery("192.0.2.1"); }
        when(queries.query(nullable(String.class))).thenReturn(Mono.just(view()));
        var http = http(true);
        for (int i = 0; i < 30; i++) { http.get().uri("/public-grid-map").exchange().expectStatus().isOk(); }
        http.get().uri(URI.create(route)).exchange().expectStatus().isEqualTo(429)
            .expectHeader().valueEquals("Retry-After", "60");
        application.close();
    }

    @Test
    void errorsAndMissingResultsCannotTurnIntoSuccessfulEmptyMaps() {
        when(queries.query(null)).thenReturn(Mono.error(new IllegalStateException("private-database-detail")), Mono.empty(),
            Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "该呼号地图暂未开放")));
        var http = http(true);
        for (int i = 0; i < 2; i++) {
            http.get().uri("/public-grid-map").exchange().expectStatus().isEqualTo(503)
                .expectBody().jsonPath("message").isEqualTo("地图数据暂不可用，请稍后重试");
        }
        http.get().uri("/public-grid-map").exchange().expectStatus().isNotFound();
    }

    @Test
    void noMutationOrAdjacentRouteIsExposed() {
        var http = http(true);
        http.post().uri("/public-grid-map").exchange().expectStatus().isNotFound();
        http.get().uri("/public-grid-map/anything").exchange().expectStatus().isNotFound();
        verifyNoInteractions(queries);
    }

    private WebTestClient http(boolean source) {
        return WebTestClient.bindToRouterFunction(endpoint.endpoint()).webFilter((exchange, chain) ->
            chain.filter(exchange.mutate().request(new ServerHttpRequestDecorator(exchange.getRequest()) {
                @Override public InetSocketAddress getRemoteAddress() {
                    return source ? new InetSocketAddress("192.0.2.1", 40000) : null;
                }
            }).build())).build();
    }

    private static GridMapQueryService.View view() {
        return new GridMapQueryService.View(1, "ALL", null, null, false, 1, 2,
            List.of(new GridMapQueryService.Cell("OM89", 2, List.of())));
    }
}
