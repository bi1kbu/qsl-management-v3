package com.bi1kbu.qsl.eqsl.qrz;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class QrzSettingsEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final QrzSettingsService service = mock(QrzSettingsService.class);
    private final Actor actor = new Actor("alice", false, true, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(new QrzSettingsEndpoint(access, service).endpoint()).build();

    @BeforeEach void authentication() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @ParameterizedTest
    @CsvSource({"GET,eqsl-qrz-settings", "PUT,eqsl-qrz-settings", "POST,eqsl-qrz-settings/retry-audit", "POST,eqsl-email-candidates"})
    void authenticationPrecedesBodyAndBusiness(String method, String suffix) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.method(HttpMethod.valueOf(method)).uri("/instances/one/" + suffix).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{").exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "", "null", "{\"version\":1.5}", "{\"version\":\"1\"}", "{\"method\":\"AUTO\"}"})
    void malformedCommandsCannotReachBusiness(String body) {
        http.put().uri("/instances/one/eqsl-qrz-settings").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }

    @Test
    void initialViewHasExplicitNullVersionAndNoCredentialFields() {
        when(service.get(actor, "one")).thenReturn(Mono.just(new QrzSettingsModels.View("one", null, null,
            QrzSettingsModels.Method.XML, false, null, false, null, null, false)));
        http.get().uri("/instances/one/eqsl-qrz-settings?callsignId=other").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody().jsonPath("version").isEmpty()
            .jsonPath("method").isEqualTo("XML").jsonPath("xmlConfigured").isEqualTo(false)
            .jsonPath("password").doesNotExist().jsonPath("cookie").doesNotExist().jsonPath("xmlCredentialRef").doesNotExist();
        verify(service).get(actor, "one");
    }

    @Test
    void candidatesUsePathScopeAndReturnEvidenceContainer() {
        var input = new QrzSettingsModels.Query("AA1AA");
        when(service.lookup(actor, "one", input)).thenReturn(Mono.just(new QrzSettingsModels.QueryResult("AA1AA",
            QrzSettingsModels.Method.XML, new QrzEmailCandidates(QrzEmailCandidates.Source.OFFICIAL_XML, List.of(), List.of()))));
        http.post().uri("/instances/one/eqsl-email-candidates?callsignId=other").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(input).exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("callsign").isEqualTo("AA1AA").jsonPath("candidates.candidates").isEmpty();
        verify(service).lookup(actor, "one", input);
    }
}
