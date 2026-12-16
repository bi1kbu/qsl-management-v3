package com.bi1kbu.qsl.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationSubmissionService;
import com.bi1kbu.qsl.application.ApplicationIntakeService;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicModels;
import java.time.Instant;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationSubmissionPublicEndpointTest {
    private final ApplicationIntakeService service = mock(ApplicationIntakeService.class);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(new ApplicationSubmissionPublicEndpoint(service).endpoint()).build();

    @Test
    void invalidBodyDoesNotSaveOrReserveAnything() {
        http.post().uri("/public-applications/submit").contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void expiredProofIsNotReportedAsSuccessfulApplication() {
        when(service.submitPublic(any(), any(), any())).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先验证邮箱")));
        http.post().uri("/public-applications/submit").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"instance\",\"application\":{},\"verificationProof\":\"expired\"}")
            .exchange().expectStatus().isBadRequest().expectBody().jsonPath("message").isEqualTo("请先验证邮箱");
    }

    @Test
    void unknownSaveResultDoesNotExposeServerDetailsOrClaimFailureToSave() {
        when(service.submitPublic(any(), any(), any())).thenReturn(Mono.error(new IllegalStateException("private-marker")));
        http.post().uri("/public-applications/submit").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"instance\",\"application\":{},\"verificationProof\":\"proof\"}")
            .exchange().expectStatus().isEqualTo(503).expectBody().jsonPath("message")
            .isEqualTo("暂时无法确认提交结果，请保留本页并核对原申请");
    }

    @Test
    void cooldownResponseExposesOnlyItsWhitelistedTimeAndCode() {
        Instant now = Instant.parse("2026-12-07T10:00:00Z");
        when(service.submitPublic(any(), any(), any())).thenReturn(Mono.error(
            new com.bi1kbu.qsl.application.ApplicationCooldownException(now.plusSeconds(12), now)));
        http.post().uri("/public-applications/submit").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"instance\",\"application\":{},\"verificationProof\":\"proof\"}")
            .exchange().expectStatus().isEqualTo(429).expectHeader().valueEquals("Retry-After", "12")
            .expectBody().jsonPath("code").isEqualTo("APPLICATION_COOLDOWN")
            .jsonPath("retryAt").isEqualTo("2026-12-07T10:00:12Z").jsonPath("retryAfterSeconds").isEqualTo(12)
            .jsonPath("cause").doesNotExist();
    }

    @Test
    void knownAcceptedRequestHasASafeDistinctErrorWithoutExposingAutomaticReviewFailure() {
        when(service.submitPublic(any(), any(), any())).thenReturn(Mono.error(
            new ApplicationIntakeService.ReviewPending(new IllegalStateException("PRIVATE_STORAGE_FAILURE"))));
        http.post().uri("/public-applications/submit").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"instance\",\"application\":{},\"verificationProof\":\"proof\"}")
            .exchange().expectStatus().isEqualTo(503).expectBody()
            .jsonPath("code").isEqualTo("APPLICATION_REVIEW_PENDING")
            .jsonPath("message").isEqualTo("申请已受理，自动审核结果待核对；请查询原申请或联系办理人员，勿重新申请")
            .jsonPath("cause").doesNotExist();
    }

    @Test
    void submissionUsesTheBodyScopeAndProofAndDoesNotReturnPrivateRequestFields() {
        when(service.submitPublic(any(), any(), any())).thenReturn(Mono.just(new ApplicationSubmissionService.Receipt(
            "application-a", Instant.EPOCH, CardApplication.State.PENDING, false, false)));
        http.post().uri("/public-applications/submit?callsignId=forged&verificationProof=forged")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("""
                {"callsignId":"instance-a","verificationProof":"PRIVATE_PROOF","application":{
                  "requestId":"11111111-1111-4111-8111-111111111111","progressToken":"PRIVATE_TOKEN",
                  "kind":"QSL","call":"BG1ABC/P","email":"visitor@example.invalid"}}
                """)
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectBody().jsonPath("applicationId").isEqualTo("application-a")
            .jsonPath("progressToken").doesNotExist().jsonPath("verificationProof").doesNotExist()
            .jsonPath("email").doesNotExist();
        var command = ArgumentCaptor.forClass(PublicModels.Submission.class);
        verify(service).submitPublic(org.mockito.ArgumentMatchers.eq("instance-a"), command.capture(),
            org.mockito.ArgumentMatchers.eq("PRIVATE_PROOF"));
        org.assertj.core.api.Assertions.assertThat(command.getValue().requestId()).isEqualTo("11111111-1111-4111-8111-111111111111");
        org.assertj.core.api.Assertions.assertThat(command.getValue().progressToken()).isEqualTo("PRIVATE_TOKEN");
        org.assertj.core.api.Assertions.assertThat(command.getValue().kind()).isEqualTo(CardApplication.Kind.QSL);
    }

    @Test
    void emptyServiceCompletionIsUnavailableAndEmptyBodyCannotInvokeTheService() {
        http.post().uri("/public-applications/submit").exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
        when(service.submitPublic(any(), any(), any())).thenReturn(Mono.empty());
        http.post().uri("/public-applications/submit").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"callsignId\":\"instance\",\"application\":{},\"verificationProof\":\"proof\"}")
            .exchange().expectStatus().isEqualTo(503).expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("暂时无法确认提交结果，请保留本页并核对原申请");
    }
}
