package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationCorrectionModels;
import com.bi1kbu.qsl.application.ApplicationCorrectionService;
import com.bi1kbu.qsl.reference.PublicBureauDirectory;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationCorrectionEndpointTest {
    private final ApplicationCorrectionService corrections = mock(ApplicationCorrectionService.class);
    private final PublicBureauDirectory bureaus = mock(PublicBureauDirectory.class);

    @Test
    void publicDirectoryRequiresAnActiveCorrectionCredentialBeforeReadingAnyBureaus() {
        when(corrections.view(any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));
        publicHttp().post().uri("/application-correction/bureaus").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("access", Map.of("applicationId", "a", "correctionId", "r", "token", "invalid")))
            .exchange().expectStatus().isNotFound().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(bureaus);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.5", "101", "\"20\""})
    void publicDirectoryRejectsInvalidSizesBeforeQuerying(String size) {
        publicHttp().post().uri("/application-correction/bureaus").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"access\":{\"applicationId\":\"a\",\"correctionId\":\"r\",\"token\":\"invalid\"},\"size\":" + size + "}")
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(bureaus, corrections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"request-correction", "correction-link", "submit-correction", "reject"})
    void backendRequiresLoginBeforeAcceptingOrParsingAnyCommand(String action) {
        var access = mock(AccessControl.class);
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        var http = WebTestClient.bindToRouterFunction(new ApplicationCorrectionEndpoint(access, corrections).endpoint()).build();

        http.method(action.equals("correction-link") ? HttpMethod.GET : HttpMethod.POST)
            .uri("/instances/a/applications/request-a/" + action)
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{").exchange()
            .expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(corrections);
    }

    @Test
    void staffOnlyCorrectionRequestReturnsItsRoundAndDeadlineWithAnExplicitNullToken() {
        var actor = new AccessControl.Actor("operator", false, false, true);
        var access = mock(AccessControl.class);
        when(access.currentActor()).thenReturn(Mono.just(actor));
        var deadline = Instant.parse("2026-11-18T01:02:03Z");
        when(corrections.request(eq(actor), eq("a"), eq("request-a"), any()))
            .thenReturn(Mono.just(new ApplicationCorrectionModels.Link("request-a", "round-a", null, deadline)));
        var http = WebTestClient.bindToRouterFunction(new ApplicationCorrectionEndpoint(access, corrections).endpoint()).build();

        http.post().uri("/instances/a/applications/request-a/request-correction")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("requestId", "command-a", "version", 1, "instructions", "请核实地址"))
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("applicationId").isEqualTo("request-a")
            .jsonPath("correctionId").isEqualTo("round-a")
            .jsonPath("deadline").isEqualTo(deadline.toString())
            .jsonPath("token").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"view", "submit", "bureaus"})
    void malformedPublicBodiesAreRejectedWithoutInvokingCorrectionService(String action) {
        publicHttp().post().uri("/application-correction/" + action)
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{").exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer");
        verifyNoInteractions(corrections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"changed@example.test\"", "\"\"", "null", "{}"})
    void publicCorrectionExplicitEmailIsRejectedBeforeBusinessCodeForEveryJsonType(String email) {
        String body = """
            {"access":{"applicationId":"request-a","correctionId":"round-a",
              "token":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"},"content":%s}
            """.formatted(contentWithEmail(email));

        publicHttp().post().uri("/application-correction/submit")
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectBody().jsonPath("message").value(value -> assertThat(value.toString()).contains("邮箱", "固定"));

        verifyNoInteractions(corrections);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"changed@example.test\"", "\"\"", "null", "{}"})
    void staffCorrectionExplicitEmailIsRejectedBeforeBusinessCodeForEveryJsonType(String email) {
        var access = mock(AccessControl.class);
        when(access.currentActor()).thenReturn(Mono.just(new AccessControl.Actor("operator", false, false, true)));
        var http = WebTestClient.bindToRouterFunction(new ApplicationCorrectionEndpoint(access, corrections).endpoint()).build();
        String body = """
            {"correctionId":"round-a","version":3,"content":%s}
            """.formatted(contentWithEmail(email));

        http.post().uri("/instances/a/applications/request-a/submit-correction")
            .contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").value(value -> assertThat(value.toString()).contains("邮箱", "固定"));

        verifyNoInteractions(corrections);
    }

    @Test
    void unexpectedPublicFailureDoesNotExposeStorageMessageOrCredential() {
        when(corrections.view(any())).thenReturn(Mono.error(new IllegalStateException("database password token secret")));
        publicHttp().post().uri("/application-correction/view").bodyValue(Map.of(
                "applicationId", "request-a", "correctionId", "round-a", "token", "private-token"))
            .exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("message").isEqualTo("暂时无法完成，请重新读取进度并核对结果");
    }

    @Test
    void expiredCorrectionRemainsAnExplicitConflict() {
        when(corrections.submit(any(ApplicationCorrectionModels.PublicSubmit.class)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "本轮补正已结束")));
        publicHttp().post().uri("/application-correction/submit").bodyValue(Map.of("access", Map.of(
                "applicationId", "request-a", "correctionId", "round-a", "token", "private-token")))
            .exchange().expectStatus().isEqualTo(409).expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("本轮补正已结束");
    }

    @Test
    void publicBoundaryHasNoBackendReviewOrGetWithCredentialsRoute() {
        publicHttp().post().uri("/instances/a/applications/request-a/reject").bodyValue(Map.of())
            .exchange().expectStatus().isNotFound();
        publicHttp().get().uri("/application-correction/view?token=private-token")
            .exchange().expectStatus().isNotFound();
        verifyNoInteractions(corrections);
    }

    private WebTestClient publicHttp() {
        return WebTestClient.bindToRouterFunction(new ApplicationCorrectionPublicEndpoint(corrections, bureaus).endpoint()).build();
    }

    private static String contentWithEmail(String email) {
        return """
            {"requestId":"00000000-0000-4000-8000-000000000001",
              "delivery":{"route":"DIRECT","contact":{"recipient":"更正收件人","addressLine2":"更正地址"}},
              "explanation":"已核实地址","email":%s}
            """.formatted(email);
    }
}
