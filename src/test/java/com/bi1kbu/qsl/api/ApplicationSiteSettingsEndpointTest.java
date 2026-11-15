package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationSiteSettingsEndpointTest {
    private static final String PATH = "/application-site-settings";
    private final AccessControl access = mock(AccessControl.class);
    private final ApplicationSiteSettingsService service = mock(ApplicationSiteSettingsService.class);
    private final Actor admin = new Actor("admin", true, true, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new ApplicationSiteSettingsEndpoint(access, service).endpoint()).build();

    @BeforeEach
    void actor() { when(access.currentActor()).thenReturn(Mono.just(admin)); }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT", "POST"})
    void unauthenticatedRequestsCannotReadDecodeOrCallTheSettingsService(String method) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        String path = method.equals("POST") ? PATH + "/retry-audit" : PATH;
        http.method(HttpMethod.valueOf(method)).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void readExposesConfiguredAndEffectiveSelectionWithoutCaching() {
        when(service.get(admin)).thenReturn(Mono.just(view()));
        http.get().uri(PATH + "?callsignId=ignored").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("version").isEqualTo(7)
            .jsonPath("defaultCallsignId").isEqualTo("selected")
            .jsonPath("effectiveCallsignId").isEqualTo("selected")
            .jsonPath("automatic").isEqualTo(false).jsonPath("auditPending").isEqualTo(false);
        verify(service).get(admin);
        verifyNoMoreInteractions(service);
    }

    @Test
    void saveUsesOnlyStrictBodyVersionAndTheChosenInstance() {
        var input = new ApplicationSiteSettingsService.Edit(7L, "selected");
        when(service.save(admin, input)).thenReturn(Mono.just(view()));
        http.put().uri(PATH + "?version=99&callsignId=other&defaultCallsignId=other")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"version\":7,\"defaultCallsignId\":\"selected\"}")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store");
        verify(service).save(admin, input);
        verifyNoMoreInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[]", "null", "{\"version\":1.5,\"defaultCallsignId\":\"selected\"}",
        "{\"version\":\"7\",\"defaultCallsignId\":\"selected\"}", "{\"version\":true,\"defaultCallsignId\":\"selected\"}",
        "{\"version\":9223372036854775808,\"defaultCallsignId\":\"selected\"}"})
    void malformedBodyOrNonIntegerVersionCannotReachBusiness(String body) {
        http.put().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void retryAuditHasItsOwnPostRoute() {
        when(service.retryAudit(admin)).thenReturn(Mono.just(view()));
        http.post().uri(PATH + "/retry-audit").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verify(service).retryAudit(admin);
        verifyNoMoreInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 404, 409, 503})
    void serviceErrorsKeepTheirStatusAndNoStore(int status) {
        when(service.get(admin)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.valueOf(status), "业务错误")));
        http.get().uri(PATH).exchange().expectStatus().isEqualTo(status)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("业务错误");
    }

    @Test
    void failedOrAbsentServiceResultNeverBecomesASuccessfulResponse() {
        when(service.get(admin)).thenReturn(Mono.error(new IllegalStateException("private-storage-detail")), Mono.empty());
        for (int attempt = 0; attempt < 2; attempt++) {
            http.get().uri(PATH).exchange().expectStatus().isEqualTo(503)
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("message").isEqualTo("全站申请设置暂不可用，请重新读取原设置核对");
        }
    }

    private static ApplicationSiteSettingsService.View view() {
        return new ApplicationSiteSettingsService.View(7, "selected", "selected", false, false);
    }
}
