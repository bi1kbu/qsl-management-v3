package com.bi1kbu.qsl.report;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class CardFlowReportEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final CardFlowReportService service = mock(CardFlowReportService.class);
    private final Actor actor = new Actor("manager", false, true, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new CardFlowReportEndpoint(access, service).endpoint()).build();
    private static final String PATH = "/instances/instance-a/card-flow-report";

    @BeforeEach void authentication() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @Test void requiresAuthenticationWithoutReadingPrivateHistory() {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.get().uri(PATH).exchange().expectStatus().isUnauthorized()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test void returnsOnlyMonthlyCountsWithoutCardOrRecipientDetails() {
        when(service.get(actor, "instance-a", "2026-01", "2026-02")).thenReturn(Mono.just(
            new CardFlowReportService.Report("2026-01", "2026-02",
                List.of(new CardFlowReportService.Month("2026-01", 2, 3),
                    new CardFlowReportService.Month("2026-02", 0, 0)), 1, 2)));
        http.get().uri(PATH + "?from=2026-01&to=2026-02").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("from").isEqualTo("2026-01").jsonPath("to").isEqualTo("2026-02")
            .jsonPath("months[0].sent").isEqualTo(2).jsonPath("months[0].received").isEqualTo(3)
            .jsonPath("months[1].sent").isEqualTo(0).jsonPath("unknownSentDate").isEqualTo(1)
            .jsonPath("unknownReceivedDate").isEqualTo(2).jsonPath("cards").doesNotExist()
            .jsonPath("recipients").doesNotExist();
    }

    @Test void exposesDeniedManagementAndValidationAsErrors() {
        when(service.get(actor, "instance-a", null, null))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理权限")));
        http.get().uri(PATH).exchange().expectStatus().isForbidden()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        when(service.get(actor, "instance-a", "2026-13", null))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "月份无效")));
        http.get().uri(PATH + "?from=2026-13").exchange().expectStatus().isBadRequest();
    }

    @Test void doesNotOfferWriteMethods() {
        http.post().uri(PATH).exchange().expectStatus().isNotFound();
        verifyNoInteractions(service);
    }
}
