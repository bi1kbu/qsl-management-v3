package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationProgress;
import com.bi1kbu.qsl.application.ApplicationProgressService;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardQuery;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.GroupVersion;
import tools.jackson.databind.json.JsonMapper;

class ApplicationProgressEndpointTest {
    private static final String PATH = "/application-progress/view";
    private static final String TOKEN = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ApplicationProgressService progress = mock(ApplicationProgressService.class);
    private final ApplicationProgressPublicEndpoint endpoint = new ApplicationProgressPublicEndpoint(progress);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(endpoint.endpoint()).build();

    @Test
    void postReturnsCurrentCorrectionRequirementsWithoutRequiringLogin() {
        var access = new ApplicationProgressService.Access("private-application", TOKEN);
        var submitted = Instant.parse("2026-11-11T03:04:05Z");
        var deadline = Instant.parse("2026-11-18T03:04:05Z");
        var result = new ApplicationProgress("BI1AAA/P", "BG1ABC", CardApplication.Kind.QSL, submitted,
            List.of(new ApplicationProgress.Choice("纪念卡", "首版", 2, 0)), CardApplication.State.WAITING_CORRECTION,
            null, false, deadline, null, "请核对收件资料", List.of());
        when(progress.get(access)).thenReturn(Mono.just(result));

        assertThat(endpoint.groupVersion()).isEqualTo(new GroupVersion("api.qsl.halo.run", "v1alpha1"));
        http.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(access).exchange()
            .expectStatus().isOk().expectHeader().contentType(MediaType.APPLICATION_JSON)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().consumeWith(response -> {
                String body = new String(response.getResponseBody(), StandardCharsets.UTF_8);
                var json = JSON.readTree(body);
                assertThat(json.propertyNames()).containsExactlyInAnyOrder("stationCallsign", "call", "kind",
                    "submittedAt", "choices", "state", "reviewedAt", "processing", "correctionDeadline",
                    "rejectionReason", "correctionInstructions", "cards");
                assertThat(json.get("stationCallsign").asText()).isEqualTo("BI1AAA/P");
                assertThat(json.get("state").asText()).isEqualTo("WAITING_CORRECTION");
                assertThat(json.get("submittedAt").asText()).isEqualTo(submitted.toString());
                assertThat(json.get("correctionDeadline").asText()).isEqualTo(deadline.toString());
                assertThat(json.get("correctionInstructions").asText()).isEqualTo("请核对收件资料");
                assertThat(json.get("cards").isEmpty()).isTrue();
                assertThat(json.get("choices").get(0).get("qsoCount").asInt()).isEqualTo(2);
                assertThat(body).doesNotContain(TOKEN, "private-application", "token", "applicationId", "delivery",
                    "email", "addressLine1", "addressLine2", "instructions", "receipt", "parcel", "cardId");
            });
        verify(progress).get(access);
        verifyNoMoreInteractions(progress);
    }

    @Test
    void postSerializesPartialCardProgressAndPublicEndReasonWithAnExplicitFieldAllowlist() {
        var access = new ApplicationProgressService.Access("private-application", TOKEN);
        var result = new ApplicationProgress("BI1AAA/P", "BG1ABC", CardApplication.Kind.QSL, Instant.EPOCH,
            List.of(new ApplicationProgress.Choice("纪念卡", "首版", 3, 0)), CardApplication.State.APPROVED,
            Instant.EPOCH, false, null, null, null, List.of(
                new ApplicationProgress.Item(1, "纪念卡", "首版", 1, ApplicationProgress.ItemState.CREATED,
                    null, Card.Stage.MADE, CardQuery.Delivery.RECEIVED, false),
                new ApplicationProgress.Item(2, "纪念卡", "首版", 1, ApplicationProgress.ItemState.ENDED,
                    "此项不再办理", null, null, false),
                new ApplicationProgress.Item(3, "纪念卡", "首版", 1, ApplicationProgress.ItemState.RESERVED,
                    null, null, null, false)));
        when(progress.get(access)).thenReturn(Mono.just(result));

        http.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(access).exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().consumeWith(response -> {
                String body = new String(response.getResponseBody(), StandardCharsets.UTF_8);
                var json = JSON.readTree(body);
                assertThat(json.propertyNames()).containsExactlyInAnyOrder("stationCallsign", "call", "kind",
                    "submittedAt", "choices", "state", "reviewedAt", "processing", "correctionDeadline",
                    "rejectionReason", "correctionInstructions", "cards");
                var items = json.get("cards");
                assertThat(items.size()).isEqualTo(3);
                for (var item : items) {
                    assertThat(item.propertyNames()).containsExactlyInAnyOrder("number", "designName", "designVersion",
                        "qsoCount", "state", "endReason", "stage", "delivery", "released");
                }
                assertThat(items.get(0).get("stage").asText()).isEqualTo("MADE");
                assertThat(items.get(0).get("delivery").asText()).isEqualTo("RECEIVED");
                assertThat(items.get(1).get("state").asText()).isEqualTo("ENDED");
                assertThat(items.get(1).get("endReason").asText()).isEqualTo("此项不再办理");
                assertThat(items.get(2).get("state").asText()).isEqualTo("RESERVED");
                assertThat(items.get(2).get("stage").isNull()).isTrue();
                assertThat(items.get(2).get("delivery").isNull()).isTrue();
                assertThat(body).doesNotContain(TOKEN, "private-application", "applicationId", "cardId", "commandId",
                    "qsoId", "actor", "addressLine1", "addressLine2", "email", "token", "tracking", "note", "parcelId");
            });
        verify(progress).get(access);
        verifyNoMoreInteractions(progress);
    }

    @Test
    void rejectedApplicationExposesTheApprovedPublicReasonAndCancelledUncreatedPlan() {
        var result = new ApplicationProgress("BI1AAA/P", "BG1ABC", CardApplication.Kind.QSL, Instant.EPOCH,
            List.of(new ApplicationProgress.Choice("纪念卡", "首版", 1, 0)), CardApplication.State.REJECTED,
            Instant.EPOCH, false, null, "所选通联无法核对", null,
            List.of(new ApplicationProgress.Item(1, "纪念卡", "首版", 1, ApplicationProgress.ItemState.CANCELLED,
                null, null, null, false)));
        when(progress.get(any())).thenReturn(Mono.just(result));

        http.post().uri(PATH).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("applicationId", "private-application", "token", TOKEN)).exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("rejectionReason").isEqualTo("所选通联无法核对")
            .jsonPath("cards[0].state").isEqualTo("CANCELLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "null", "\"not-an-access-object\"", "{\"applicationId\":{},\"token\":{}}"})
    void malformedOrNullJsonIsRejectedBeforeTheProgressService(String body) {
        http.post().uri(PATH).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("status").isEqualTo(400)
            .jsonPath("message").isEqualTo("申请进度凭据或格式无效");

        verifyNoInteractions(progress);
    }

    @Test
    void emptyPostBodyIsRejectedWithoutUsingCredentialsFromTheQueryString() {
        http.post().uri(PATH + "?applicationId=private-application&token=" + TOKEN)
            .contentType(MediaType.APPLICATION_JSON).exchange()
            .expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("message").isEqualTo("申请进度凭据或格式无效");

        verifyNoInteractions(progress);
    }

    @Test
    void queryCredentialsDoNotFillFieldsMissingFromTheJsonBody() {
        var access = new ApplicationProgressService.Access(null, null);
        when(progress.get(access)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
            "private credential validation details")));

        http.post().uri(PATH + "?applicationId=private-application&token=" + TOKEN)
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange()
            .expectStatus().isNotFound().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("此申请进度链接不可用");

        verify(progress).get(access);
        verifyNoMoreInteractions(progress);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing application private-application", "wrong token private-token", "unavailable private scope"})
    void allNotFoundReasonsUseTheSamePublicResponse(String reason) {
        when(progress.get(any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, reason)));

        http.post().uri(PATH).bodyValue(Map.of("applicationId", "private-application", "token", TOKEN))
            .exchange().expectStatus().isNotFound()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("status").isEqualTo(404)
            .jsonPath("message").isEqualTo("此申请进度链接不可用");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unexpectedAndServiceUnavailableErrorsAreSanitizedAsFailures(boolean knownUnavailable) {
        String secret = "private-token database password PRIVATE_ADDRESS";
        var failure = knownUnavailable
            ? new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, secret, new IllegalStateException(secret))
            : new IllegalStateException(secret);
        when(progress.get(any())).thenReturn(Mono.error(failure));

        http.post().uri(PATH).bodyValue(Map.of("applicationId", "private-application", "token", TOKEN))
            .exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().consumeWith(response -> {
                String body = new String(response.getResponseBody(), StandardCharsets.UTF_8);
                assertThat(JSON.readTree(body).get("status").asInt()).isEqualTo(503);
                assertThat(JSON.readTree(body).get("message").asText()).isEqualTo("暂时无法读取申请进度，请稍后重试");
                assertThat(body).doesNotContain("private-token", "database", "password", "PRIVATE_ADDRESS",
                    "private-application", TOKEN, "cause", "stackTrace");
            });
    }

    @Test
    void getWithQueryCredentialsIsNotAnAvailableRoute() {
        http.get().uri(PATH + "?applicationId=private-application&token=" + TOKEN)
            .exchange().expectStatus().isNotFound();

        verifyNoInteractions(progress);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/application-progress/submit", "/application-progress/confirm-receipt",
        "/application-correction/submit", "/instances/a/applications/private-application/approve",
        "/instances/a/applications/private-application/reject"})
    void progressBoundaryDoesNotExposeMutationOrBackendRoutes(String path) {
        http.post().uri(path).bodyValue(Map.of("applicationId", "private-application", "token", TOKEN))
            .exchange().expectStatus().isNotFound();

        verifyNoInteractions(progress);
    }
}
