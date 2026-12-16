package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.parcel.ParcelService;
import com.bi1kbu.qsl.parcel.ParcelModels;
import com.bi1kbu.qsl.parcel.ReceiptEntryService;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ReceiptEndpointTest {
    private final ParcelService parcels = mock(ParcelService.class);
    private final ReceiptEntryService entries = mock(ReceiptEntryService.class);
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        http = WebTestClient.bindToRouterFunction(new ReceiptEndpoint(parcels, entries).endpoint()).build();
    }

    @Test
    void loadingPageCannotConfirmAndDoesNotCacheOrLeakReferrers() {
        http.get().uri("/receipt").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value)
                .contains("frame-ancestors 'none'", "connect-src 'self'"));
        http.get().uri("/receipt/confirm").exchange().expectStatus().isNotFound();
        verifyNoInteractions(parcels);
    }

    @Test
    void embeddedPageAllowsOnlySameOriginAncestorsAndStillDoesNotReadPrivateCards() {
        http.get().uri("/receipt?embed=1").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value)
                .contains("frame-ancestors 'self';", "connect-src 'self'", "form-action 'none'"));
        verifyNoInteractions(parcels);
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "0", "https://other.example"})
    void otherEmbedValuesDoNotPermitFraming(String embed) {
        http.get().uri("/receipt?embed=" + embed).exchange().expectStatus().isOk()
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value)
                .contains("frame-ancestors 'none'"));
        verifyNoInteractions(parcels);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/receipt/view", "/receipt/confirm"})
    void invalidCapabilityReturnsOnlyGenericFailure(String path) {
        var failure = Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "private group and address"));
        when(parcels.publicView(any())).thenReturn(failure.cast(com.bi1kbu.qsl.parcel.ParcelModels.PublicReceipt.class));
        when(parcels.confirm(any())).thenReturn(failure.cast(com.bi1kbu.qsl.parcel.ParcelModels.PublicReceipt.class));
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isNotFound()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectBody().json("{\"status\":404,\"message\":\"此确认入口不可用\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{broken", "[]"})
    void malformedPayloadIsRejectedBeforeBusinessAction(String body) {
        http.post().uri("/receipt/confirm").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest()
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(parcels);
    }

    @Test
    void numberEntryReturnsOnlyResolvedScopeAndCallsign() {
        when(entries.entry(null)).thenReturn(Mono.just(new ReceiptEntryService.Entry("a", "BI1AAA")));
        http.post().uri("/receipt/entry").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectBody().json("{\"callsignId\":\"a\",\"callsign\":\"BI1AAA\"}");
        verifyNoInteractions(parcels);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/receipt/lookup", "/receipt/confirm-by-number"})
    void numberRequestsHaveTheSamePrivateFailureBoundary(String path) {
        var failure = Mono.<ParcelModels.PublicReceipt>error(new ResponseStatusException(HttpStatus.NOT_FOUND, "private recipient"));
        when(parcels.lookup(any())).thenReturn(failure);
        when(parcels.confirmByNumber(any())).thenReturn(failure);
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isNotFound()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectBody().json("{\"status\":404,\"message\":\"此确认入口不可用\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/receipt/entry", "/receipt/lookup", "/receipt/confirm-by-number"})
    void newRoutesRejectMalformedBodiesBeforeResolvingOrWriting(String path) {
        http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{broken")
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(parcels, entries);
        http.get().uri(path).exchange().expectStatus().isNotFound();
    }
}
