package com.bi1kbu.qsl.card;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.eyeball.EyeballActivityService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class PreissuedCardEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final PreissuedCardService cards = mock(PreissuedCardService.class);
    private final Actor actor = new Actor("operator", false, false, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(new PreissuedCardEndpoint(access, cards).endpoint()).build();

    @BeforeEach
    void authenticate() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"2\"", "true", "[]", "9223372036854775808"})
    void fractionalCoercedOrOverflowingBatchQuantityCannotReachTheService(String quantity) {
        http.post().uri("/instances/Scope-A/preissued-cards").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"requestId\":\"x\",\"cardDesignId\":\"design\",\"designVersion\":1,\"quantity\":" + quantity + "}")
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(cards);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"UNKNOWN\"", "1", "true", "{}"})
    void invalidProductionMethodCannotReachIssuance(String method) {
        http.post().uri("/instances/Scope-A/preissued-cards/card/issue").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"requestId\":\"x\",\"version\":1,\"call\":\"BG1ABC\",\"method\":" + method + "}")
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(cards);
    }

    @Test
    void partialBatchRemainsExplicitAndUsesOnlyThePathScope() {
        when(cards.create(eq(actor), eq("Scope-A"), any())).thenReturn(Mono.just(new PreissuedCardModels.Batch(
            List.of(), 3, false, new PreissuedCardModels.Failure("eye-blank-1", 1, 503, "已保存，审计待补记"))));
        http.post().uri("/instances/Scope-A/preissued-cards?callsignId=foreign").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"requestId\":\"x\",\"cardDesignId\":\"design\",\"designVersion\":1,\"quantity\":3}")
            .exchange().expectStatus().isOk().expectBody().jsonPath("complete").isEqualTo(false)
            .jsonPath("failure.status").isEqualTo(503).jsonPath("failure.cardId").isEqualTo("eye-blank-1");
        verify(cards).create(actor, "Scope-A", new PreissuedCardModels.Create("x", "design", 1L, 3L));
    }

    @Test
    void activityPreviewIsNotMistakenForACardIdentifier() {
        when(cards.activityMatch(actor, "Scope-A", "2026-12-07"))
            .thenReturn(Mono.just(new EyeballActivityService.DateMatch("2026-12-07", null, List.of())));
        http.get().uri("/instances/Scope-A/preissued-cards/activity-match?date=2026-12-07")
            .exchange().expectStatus().isOk().expectBody().jsonPath("date").isEqualTo("2026-12-07")
            .jsonPath("activity").isEmpty();
        verify(cards).activityMatch(actor, "Scope-A", "2026-12-07");
    }

    @Test
    void anonymousEntryCannotCreateInspectOrIssue() {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        for (String suffix : List.of("", "/inspect-batch", "/card/issue")) {
            http.post().uri("/instances/Scope-A/preissued-cards" + suffix).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectStatus().isUnauthorized();
        }
        http.get().uri("/instances/Scope-A/preissued-cards").exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(cards);
    }
}
