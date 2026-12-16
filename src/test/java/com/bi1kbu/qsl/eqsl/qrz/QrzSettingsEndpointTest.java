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
    @CsvSource({"GET,qrz-settings", "PUT,qrz-settings", "POST,qrz-settings/retry-audit", "POST,qrz-email-candidates",
        "GET,qrz-web-session", "PUT,qrz-web-session", "POST,qrz-web-session-retry-audit"})
    void authenticationPrecedesBodyAndBusiness(String method, String suffix) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.method(HttpMethod.valueOf(method)).uri("/" + suffix).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{").exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "", "null", "{\"version\":1.5}", "{\"version\":\"1\"}", "{\"method\":\"AUTO\"}"})
    void malformedCommandsCannotReachBusiness(String body) {
        http.put().uri("/qrz-settings").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }

    @Test
    void initialViewHasExplicitNullVersionAndNoCredentialFields() {
        when(service.get(actor)).thenReturn(Mono.just(new QrzSettingsModels.View(null, null,
            QrzSettingsModels.Method.WEB, false, null, null, null, false)));
        http.get().uri("/qrz-settings").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody().jsonPath("version").isEmpty()
            .jsonPath("method").isEqualTo("WEB").jsonPath("xmlConfigured").isEqualTo(false)
            .jsonPath("password").doesNotExist().jsonPath("cookie").doesNotExist().jsonPath("xmlCredentialRef").doesNotExist();
        verify(service).get(actor);
    }

    @Test
    void candidatesUseAuthenticatedActorAndReturnEvidenceContainer() {
        var input = new QrzSettingsModels.Query("AA1AA");
        when(service.lookup(actor, input)).thenReturn(Mono.just(new QrzSettingsModels.QueryResult("AA1AA",
            QrzSettingsModels.Method.XML, new QrzEmailCandidates(QrzEmailCandidates.Source.OFFICIAL_XML, List.of(), List.of()),
            new QrzProfileDetails("Test Operator", "China", "Test Road", "100000", null, null,
                "QRZ.COM XML", "addr1: Test Road", List.of()))));
        http.post().uri("/qrz-email-candidates?username=another-user").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(input).exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("callsign").isEqualTo("AA1AA").jsonPath("candidates.candidates").isEmpty()
            .jsonPath("profile.address").isEqualTo("Test Road").jsonPath("webProfile").doesNotExist();
        verify(service).lookup(actor, input);
    }

    @Test
    void webExpirationHasAnExplicitCodeDistinctFromEmptyUpstreamResponse() {
        var input = new QrzSettingsModels.Query("AA1AA");
        when(service.lookup(actor, input)).thenReturn(Mono.error(new QrzHttp.WebSessionExpired()),
            Mono.error(QrzHttp.failure(HttpStatus.BAD_GATEWAY, "QRZ返回空响应")));
        http.post().uri("/qrz-email-candidates").contentType(MediaType.APPLICATION_JSON).bodyValue(input).exchange()
            .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY).expectBody().jsonPath("code").isEqualTo("QRZ_WEB_SESSION_EXPIRED");
        http.post().uri("/qrz-email-candidates").contentType(MediaType.APPLICATION_JSON).bodyValue(input).exchange()
            .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY).expectBody().jsonPath("code").doesNotExist();
    }
}
