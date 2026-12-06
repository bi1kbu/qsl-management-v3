package com.bi1kbu.qsl.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationSettingsService;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicApplicationEntryService;
import com.bi1kbu.qsl.reference.PublicBureauDirectory;
import com.bi1kbu.qsl.application.PublicModels;
import com.bi1kbu.qsl.application.PublicQsoQueryService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationPublicQueryEndpointTest {
    private final PublicApplicationEntryService entry = mock(PublicApplicationEntryService.class);
    private final PublicQsoQueryService qsos = mock(PublicQsoQueryService.class);
    private final PublicBureauDirectory bureaus = mock(PublicBureauDirectory.class);
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new ApplicationPublicQueryEndpoint(entry, qsos, bureaus, settings).endpoint()).build();

    @ParameterizedTest
    @ValueSource(strings = {"entry", "online-callsign", "qsos", "designs", "bureaus"})
    void malformedRequestCannotStartAQuery(String route) {
        http.post().uri("/public-applications/" + route).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{").exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer");
        verifyNoInteractions(entry, qsos, bureaus, settings);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "101", "1.5", "\"20\""})
    void invalidQuerySizeDoesNotReachStorage(String size) {
        http.post().uri("/public-applications/qsos").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"instance\",\"call\":\"BG1ABC\",\"size\":" + size + "}")
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(qsos);
    }

    @Test
    void qsoQueryPassesExplicitScopeAndUsesBoundedPaginationWithoutDefaultResolution() {
        when(qsos.query("instance", "BG1ABC/P", 1, 20))
            .thenReturn(Mono.just(new PublicModels.Qsos("BG1ABC", List.of(), 1, 20, 0)));
        http.post().uri("/public-applications/qsos").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", "instance", "call", "BG1ABC/P"))
            .exchange().expectStatus().isOk().expectBody().jsonPath("call").isEqualTo("BG1ABC")
            .jsonPath("total").isEqualTo(0);
        verify(qsos).query("instance", "BG1ABC/P", 1, 20);
        verifyNoInteractions(entry);
    }

    @ParameterizedTest
    @CsvSource({"BG1ABC/P,false", "EA8/BG1ABC/P,true"})
    void onlineCallsignOnlyAsksForASubjectWhenTheOpenEntryCannotInferOne(String call, boolean needed) {
        when(settings.requireOpen("open", ApplicationSettingsService.Kind.EYEBALL))
            .thenReturn(Mono.just(new ApplicationSettingsService.OpenInstance(mock(CallsignInstance.class), 2, false)));

        http.post().uri("/public-applications/online-callsign").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", "open", "call", call)).exchange().expectStatus().isOk()
            .expectBody().jsonPath("requiresSubject").isEqualTo(needed);
        verifyNoInteractions(entry, qsos, bureaus);
    }

    @ParameterizedTest
    @ValueSource(strings = {"closed", "unknown"})
    void onlineCallsignCheckDoesNotResolveAnotherInstance(String scope) {
        when(settings.requireOpen(scope, ApplicationSettingsService.Kind.EYEBALL))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));

        http.post().uri("/public-applications/online-callsign").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", scope, "call", "BG1ABC")).exchange().expectStatus().isNotFound();
        verifyNoInteractions(entry, qsos, bureaus);
    }

    @Test
    void unavailableExplicitEntryCannotFallBackInTheEndpoint() {
        when(entry.entry("closed", CardApplication.Kind.QSL)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "此呼号暂未开放这类申请")));
        http.post().uri("/public-applications/entry").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", "closed", "kind", "QSL"))
            .exchange().expectStatus().isNotFound();
        verify(entry).entry("closed", CardApplication.Kind.QSL);
        verifyNoInteractions(qsos, bureaus);
    }

    @Test
    void bureauDirectoryRequiresTheSelectedApplicationEntryToBeOpen() {
        when(settings.requireOpen("closed", ApplicationSettingsService.Kind.EYEBALL))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));
        http.post().uri("/public-applications/bureaus").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", "closed", "kind", "EYEBALL"))
            .exchange().expectStatus().isNotFound();
        verifyNoInteractions(bureaus);
    }

    @Test
    void unexpectedInfrastructureFailureDoesNotLeakStoredContentOrClaimAnEmptyList() {
        when(qsos.designs(any(), any())).thenReturn(Mono.error(new IllegalStateException("private-storage-marker")));
        http.post().uri("/public-applications/designs").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("callsignId", "instance", "kind", "QSL"))
            .exchange().expectStatus().isEqualTo(503).expectBody()
            .jsonPath("message").isEqualTo("暂时无法读取，请稍后重试").jsonPath("items").doesNotExist();
    }
}
