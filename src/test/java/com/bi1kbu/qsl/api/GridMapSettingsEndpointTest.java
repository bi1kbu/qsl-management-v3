package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.callsign.GridMapSettingsService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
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

class GridMapSettingsEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final GridMapSettingsService instances = mock(GridMapSettingsService.class);
    private final ApplicationSiteSettingsService site = mock(ApplicationSiteSettingsService.class);
    private final Actor actor = new Actor("actor", false, true, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new GridMapSettingsEndpoint(access, instances, site).endpoint()).build();

    @BeforeEach
    void authentication() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @ParameterizedTest
    @CsvSource({"GET,/instances/one/grid-map-settings", "PUT,/instances/one/grid-map-settings",
        "POST,/instances/one/grid-map-settings/retry-audit", "GET,/grid-map-site-settings",
        "PUT,/grid-map-site-settings", "POST,/grid-map-site-settings/retry-audit"})
    void everySettingsRouteRequiresAuthenticationBeforeServiceOrBody(String method, String path) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.method(HttpMethod.valueOf(method)).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(instances, site);
    }

    @Test
    void instanceWriteUsesRouteIdentityAndStrictBodyThenReturnsCurrentVersion() {
        var input = new GridMapSettingsService.Edit(7L, false);
        when(instances.save(actor, "one", input)).thenReturn(Mono.just(new GridMapSettingsService.View(9, false, true, false)));
        http.put().uri("/instances/one/grid-map-settings?callsignId=other&version=99")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"version\":7,\"enabled\":false}")
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("version").isEqualTo(9).jsonPath("enabled").isEqualTo(false);
        verify(instances).save(actor, "one", input);
    }

    @Test
    void globalWriteKeepsItsOwnPermissionCheckedService() {
        var input = new ApplicationSiteSettingsService.GridMapEdit(1L, true);
        when(site.saveGridMap(actor, input)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅超管")));
        http.put().uri("/grid-map-site-settings").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":1,\"showCallsigns\":true}").exchange().expectStatus().isForbidden();
        verify(site).saveGridMap(actor, input);
        verifyNoInteractions(instances);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "", "null", "{\"version\":1.2,\"enabled\":false}", "{\"version\":\"1\",\"enabled\":false}"})
    void malformedSettingsCannotReachBusiness(String body) {
        http.put().uri("/instances/one/grid-map-settings").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(instances, site);
    }
}
