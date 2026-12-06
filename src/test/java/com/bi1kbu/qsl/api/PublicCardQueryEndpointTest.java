package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.PublicCardQueryService;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class PublicCardQueryEndpointTest {
    private static final String ENTRY = "/public-card-query/entry";
    private static final String RECORDS = "/public-card-query/records";
    private static final PublicCardQueryService.Entry OPEN_ENTRY = new PublicCardQueryService.Entry("station-a", "BI1ABC",
        new PublicCardQueryService.Summary(6, 12, 4, 3, 1, 1, 4));
    private final PublicCardQueryService service = mock(PublicCardQueryService.class);
    private final PublicCardQueryEndpoint endpoint = new PublicCardQueryEndpoint(service);

    @AfterEach
    void closeLimits() { endpoint.stop(); }

    @Test
    void defaultEntryAndSeparateRecordPagesUseTheConfirmedRequestAndResponseFields() {
        when(service.entry(null)).thenReturn(Mono.just(OPEN_ENTRY));
        when(service.records("station-a", "JA1ABC/P", 2, 3, 20)).thenReturn(Mono.just(new PublicCardQueryService.Records("JA1ABC",
            new PublicCardQueryService.Page<>(List.of(), 2, 20, 19), new PublicCardQueryService.Page<>(List.of(), 3, 20, 43))));
        var http = http(true);

        http.post().uri(ENTRY).contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of()).exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer").expectBody()
            .jsonPath("callsignId").isEqualTo("station-a").jsonPath("call").isEqualTo("BI1ABC")
            .jsonPath("summary.qsoTotal").isEqualTo(12).jsonPath("summary.receivedTotal").isEqualTo(4)
            .jsonPath("summary.address").doesNotExist();
        http.post().uri(RECORDS).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", "station-a", "call", "JA1ABC/P", "qsoPage", 2, "cardPage", 3)).exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("call").isEqualTo("JA1ABC").jsonPath("qsos.page").isEqualTo(2).jsonPath("cards.page").isEqualTo(3)
            .jsonPath("qsos.total").isEqualTo(19).jsonPath("cards.total").isEqualTo(43);
        verify(service).entry(null);
        verify(service).records("station-a", "JA1ABC/P", 2, 3, 20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"20\"", "1.5", "101", "0"})
    void invalidPaginationFailsBeforeReading(String size) {
        http(true).post().uri(RECORDS).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"station-a\",\"call\":\"JA1ABC/P\",\"size\":" + size + "}").exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void rateLimitAppliesAcrossBothRoutesWithoutTrustingVisitorHeaders() {
        when(service.entry(null)).thenReturn(Mono.just(OPEN_ENTRY));
        var http = http(true);
        for (int i = 0; i < 30; i++) {
            http.post().uri(ENTRY).contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of()).exchange().expectStatus().isOk();
        }
        http.post().uri(URI.create(RECORDS + ";parameter=1")).header("X-Forwarded-For", "198.51.100.19")
            .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of()).exchange()
            .expectStatus().isEqualTo(429).expectHeader().valueEquals("Retry-After", "60");
    }

    @Test
    void unmappedRoutesAndMissingSourceDoNotReachBusinessQueries() {
        http(true).get().uri(ENTRY).exchange().expectStatus().isNotFound();
        http(true).post().uri(RECORDS + "/update").exchange().expectStatus().isNotFound();
        http(false).post().uri(ENTRY).header("X-Forwarded-For", "192.0.2.1")
            .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of()).exchange().expectStatus().isEqualTo(503);
        verifyNoInteractions(service);
    }

    @Test
    void readFailuresAreUnavailableWithoutStorageDetailsOrSuccessfulEmptyData() {
        when(service.entry(null)).thenReturn(Mono.error(new IllegalStateException("PRIVATE_DB_ERROR")), Mono.empty());
        var http = http(true);
        for (int i = 0; i < 2; i++) {
            http.post().uri(ENTRY).contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of()).exchange()
                .expectStatus().isEqualTo(503).expectBody()
                .jsonPath("message").isEqualTo("暂时无法读取卡片查询资料，请稍后重试").jsonPath("summary").doesNotExist();
        }
    }

    private WebTestClient http(boolean source) {
        return WebTestClient.bindToRouterFunction(endpoint.endpoint()).webFilter((exchange, chain) ->
            chain.filter(exchange.mutate().request(new ServerHttpRequestDecorator(exchange.getRequest()) {
                @Override public InetSocketAddress getRemoteAddress() {
                    return source ? new InetSocketAddress("192.0.2.1", 40000) : null;
                }
            }).build())).build();
    }
}
