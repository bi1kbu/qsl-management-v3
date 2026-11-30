package com.bi1kbu.qsl.eqsl.template;

import static com.bi1kbu.qsl.eqsl.template.EqslTemplateLayoutTest.element;
import static com.bi1kbu.qsl.eqsl.template.EqslTemplateLayoutTest.layout;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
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

class EqslTemplateEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final EqslTemplateService service = mock(EqslTemplateService.class);
    private final Actor actor = new Actor("alice", false, true, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(new EqslTemplateEndpoint(access, service).endpoint()).build();

    @BeforeEach void authentication() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @ParameterizedTest
    @CsvSource({"GET,/eqsl-template-options?callsignId=one", "GET,/instances/one/eqsl-templates",
        "GET,/instances/one/eqsl-templates/template", "POST,/instances/one/eqsl-templates",
        "PUT,/instances/one/eqsl-templates/template", "POST,/instances/one/eqsl-templates/template/retry-audit",
        "POST,/instances/one/eqsl-templates/preview", "POST,/instances/one/eqsl-templates/validate-json"})
    void authenticationRunsBeforeBodyOrBusiness(String method, String path) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.method(HttpMethod.valueOf(method)).uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void jsonValidationAcceptsUnmodifiedTextAndUsesPathScope() {
        var shape = layout(element("a", "中文"));
        String draft = "{\n  \"name\": \"中文\"\n}";
        when(service.validateJson(actor, "one", "template", draft)).thenReturn(
            Mono.just(new EqslTemplateModels.ValidatedDraft("中文", true, shape, null, true)));
        http.post().uri("/instances/one/eqsl-templates/validate-json?templateId=template&callsignId=other")
            .contentType(new MediaType("text", "plain", java.nio.charset.StandardCharsets.UTF_8))
            .bodyValue(draft).exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("name").isEqualTo("中文").jsonPath("layout.elements[0].id").isEqualTo("a")
            .jsonPath("imageIgnored").isEqualTo(true);
    }

    @Test
    void previewUsesPathScopeReturnsPngAndPreventsCaching() {
        var request = new EqslTemplateModels.Preview("template", "qso", "image", layout(element("a", "中文 {{call}}")));
        byte[] png = {(byte) 0x89, 80, 78, 71, 13, 10, 26, 10};
        when(service.preview(actor, "one", request)).thenReturn(Mono.just(png));
        http.post().uri("/instances/one/eqsl-templates/preview?callsignId=other").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request).exchange().expectStatus().isOk().expectHeader().contentType(MediaType.IMAGE_PNG)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff").expectBody(byte[].class).isEqualTo(png);
        verify(service).preview(actor, "one", request);
    }

    @Test
    void updateCarriesBothVersionsAndRetryReturnsFullCurrentView() {
        var shape = layout(element("a", "中文"));
        var input = new EqslTemplateModels.Update(4L, "business-revision", "模板", true, "image", shape);
        var view = new EqslTemplateModels.View("template", "one", 6L, "new-revision", "模板", true, shape,
            null, "alice", Instant.EPOCH, "alice", Instant.EPOCH, false);
        when(service.update(actor, "one", "template", input)).thenReturn(Mono.just(view));
        when(service.retryAudit(actor, "one", "template")).thenReturn(Mono.just(view));
        http.put().uri("/instances/one/eqsl-templates/template").contentType(MediaType.APPLICATION_JSON).bodyValue(input)
            .exchange().expectStatus().isOk().expectBody().jsonPath("version").isEqualTo(6)
            .jsonPath("businessRevision").isEqualTo("new-revision").jsonPath("name").isEqualTo("模板");
        http.post().uri("/instances/one/eqsl-templates/template/retry-audit").exchange().expectStatus().isOk()
            .expectBody().jsonPath("id").isEqualTo("template").jsonPath("auditPending").isEqualTo(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "", "null", "{\"version\":1.5}", "{\"version\":\"1\"}",
        "{\"layout\":{\"width\":1.5}}", "{\"layout\":{\"elements\":[{\"x\":\"5\"}]}}"})
    void malformedBodiesCannotReachBusiness(String body) {
        http.put().uri("/instances/one/eqsl-templates/template").contentType(MediaType.APPLICATION_JSON).bodyValue(body)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }

    @Test
    void missingScopeInvalidPageAndServiceDiagnosticsHaveExplicitJsonErrors() {
        http.get().uri("/eqsl-template-options").exchange().expectStatus().isBadRequest();
        http.get().uri("/instances/one/eqsl-templates?page=1.2").exchange().expectStatus().isBadRequest();
        http.get().uri("/instances/one/eqsl-templates?availableOnly=1").exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
        when(service.get(actor, "one", "template")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "权限已撤销")));
        http.get().uri("/instances/one/eqsl-templates/template").exchange().expectStatus().isForbidden()
            .expectHeader().contentType(MediaType.APPLICATION_JSON).expectBody()
            .jsonPath("status").isEqualTo(403).jsonPath("message").isEqualTo("权限已撤销");
    }
}
