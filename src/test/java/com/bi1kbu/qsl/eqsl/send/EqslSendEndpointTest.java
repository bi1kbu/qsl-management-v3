package com.bi1kbu.qsl.eqsl.send;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.eqsl.card.EqslBuildCandidates;
import com.bi1kbu.qsl.eqsl.card.EqslCardModels;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
import com.bi1kbu.qsl.eqsl.card.EqslSendCandidates;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

class EqslSendEndpointTest {
    final AccessControl access = mock(AccessControl.class);
    final EqslSendService service = mock(EqslSendService.class);
    final EqslCardService cards = mock(EqslCardService.class);
    final EqslBuildCandidates candidates = mock(EqslBuildCandidates.class);
    final EqslSendCandidates sendCandidates = mock(EqslSendCandidates.class);
    final Actor actor = new Actor("alice", false, true, true);
    final WebTestClient http = WebTestClient.bindToRouterFunction(new EqslSendEndpoint(access, service, cards, candidates, sendCandidates).endpoint()).build();
    static final String TASKS = "/instances/one/eqsl-send-tasks";
    static final String CARD = "/instances/one/eqsl-cards/card";
    @BeforeEach void authenticate() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @ParameterizedTest
    @CsvSource({"GET,/eqsl-send-tasks", "POST,/eqsl-send-tasks", "GET,/eqsl-send-tasks/build-candidates", "GET,/qsos/qso/eqsl-build-candidate", "GET,/eqsl-send-tasks/send-candidates", "GET,/eqsl-send-tasks/task", "GET,/eqsl-send-tasks/task/items",
        "GET,/eqsl-send-tasks/task/items/1/preview", "POST,/eqsl-send-tasks/task/confirm", "POST,/eqsl-send-tasks/task/continue",
        "POST,/eqsl-send-tasks/task/pause", "POST,/eqsl-send-tasks/task/cancel", "POST,/eqsl-send-tasks/task/retry-audit", "GET,/eqsl-cards/card",
        "POST,/eqsl-cards/card/void", "POST,/eqsl-cards/card/rebuild", "POST,/eqsl-cards/card/send", "POST,/eqsl-cards/card/retry-audit"})
    void allRoutesAuthenticateBeforeParsingOrBusiness(String method, String path) {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.method(HttpMethod.valueOf(method)).uri("/instances/one" + path).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service, cards, candidates, sendCandidates);
    }

    @Test void buildCandidatesDefaultsToUnbuiltAndAcceptsExplicitToggle() {
        var query = QsoQuery.page(1, 20);
        when(candidates.list(actor, "one", query, false)).thenReturn(Mono.just(new EqslBuildCandidates.Page(List.of(), 1, 20, 0, Map.of(), Map.of())));
        when(candidates.list(actor, "one", query, true)).thenReturn(Mono.just(new EqslBuildCandidates.Page(List.of(), 1, 20, 0, Map.of("qso", "made"),
            Map.of("pending", new EqslSendModels.PendingBuild("task", EqslSendTask.State.DRAFT)))));
        http.get().uri(TASKS + "/build-candidates").exchange().expectStatus().isOk()
            .expectBody().jsonPath("builtCards").isEmpty();
        http.get().uri(TASKS + "/build-candidates?includeBuilt=true").exchange().expectStatus().isOk()
            .expectBody().jsonPath("builtCards.qso").isEqualTo("made")
            .jsonPath("pendingBuilds.pending.taskId").isEqualTo("task").jsonPath("pendingBuilds.pending.state").isEqualTo("DRAFT");
        http.get().uri(TASKS + "/build-candidates?includeBuilt=yes").exchange().expectStatus().isBadRequest();
    }

    @Test void sendCandidatesKeepsPathScopeAndValidatesFilterAndPagination() {
        when(sendCandidates.list(actor, "one", CardQuery.page(1, 20), false))
            .thenReturn(Mono.just(new EqslSendCandidates.Page(List.of(), 1, 20, 0)));
        var search = CardQuery.of(null, null, null, null, 2, 20, null, null, "BI1AAA");
        when(sendCandidates.list(actor, "one", search, true))
            .thenReturn(Mono.just(new EqslSendCandidates.Page(List.of(), 2, 20, 21)));
        http.get().uri(TASKS + "/send-candidates").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectBody().jsonPath("page").isEqualTo(1);
        http.get().uri(TASKS + "/send-candidates?page=2&keyword=BI1AAA&includeSent=true&callsignId=other")
            .exchange().expectStatus().isOk().expectBody().jsonPath("total").isEqualTo(21);
        http.get().uri(TASKS + "/send-candidates?includeSent=yes").exchange().expectStatus().isBadRequest();
        http.get().uri(TASKS + "/send-candidates?size=101").exchange().expectStatus().isBadRequest();
    }

    @Test void prepareAndConfirmPreservePathScopeFrozenInputAndVersionContract() {
        var input = new EqslSendModels.Build("request", "image", List.of("qso"));
        var version = new EqslSendModels.Version(4L, "revision");
        var confirmation = new EqslSendModels.Confirm(4L, "revision", null);
        when(service.prepareBuild(actor, "one", input)).thenReturn(Mono.just(task()));
        when(service.confirm(actor, "one", "task", confirmation)).thenReturn(Mono.just(task()));
        http.post().uri(TASKS + "?kind=BUILD&callsignId=other").contentType(MediaType.APPLICATION_JSON).bodyValue(input).exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store").expectBody()
            .jsonPath("taskId").isEqualTo("task").jsonPath("businessRevision").isEqualTo("revision")
            .jsonPath("counts.waiting").isEqualTo(1).jsonPath("runner").isEmpty();
        http.post().uri(TASKS + "/task/confirm").contentType(MediaType.APPLICATION_JSON).bodyValue(version).exchange()
            .expectStatus().isOk().expectBody().jsonPath("version").isEqualTo(4);
        verify(service).prepareBuild(actor, "one", input); verify(service).confirm(actor, "one", "task", confirmation);
    }

    @Test void confirmAcceptsOnlyIntegerItemNumbers() {
        var confirmation = new EqslSendModels.Confirm(4L, "revision", List.of(2L, 3L));
        when(service.confirm(actor, "one", "task", confirmation)).thenReturn(Mono.just(task()));
        http.post().uri(TASKS + "/task/confirm").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(confirmation).exchange().expectStatus().isOk();
        http.post().uri(TASKS + "/task/confirm").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":4,\"businessRevision\":\"revision\",\"selectedItemNumbers\":[\"2\"]}")
            .exchange().expectStatus().isBadRequest();
        verify(service).confirm(actor, "one", "task", confirmation);
    }

    @Test void cardResendCarriesExplicitDuplicateRiskAndVoidReturnsFullCard() {
        var input = new EqslSendModels.Resend("request", 3L, "card-revision", "mail", "a@example.com", true);
        when(service.resend(actor, "one", "card", input)).thenReturn(Mono.just(task()));
        http.post().uri(CARD + "/send").contentType(MediaType.APPLICATION_JSON).bodyValue(input).exchange().expectStatus().isOk();
        verify(service).resend(actor, "one", "card", input);
        var command = new EqslCardModels.Void(3L, "card-revision", "更正已发卡");
        var view = new EqslCardModels.CardView("card", "one", 5L, "new", "ELECTRONIC", null, null, true, "更正已发卡",
            "alice", Instant.EPOCH, "alice", Instant.EPOCH, false, List.of(), false, false, false, null);
        when(cards.voidCard(actor, "one", "card", command)).thenReturn(Mono.just(view));
        http.post().uri(CARD + "/void").contentType(MediaType.APPLICATION_JSON).bodyValue(command).exchange().expectStatus().isOk()
            .expectBody().jsonPath("cardId").isEqualTo("card").jsonPath("deliveryForm").isEqualTo("ELECTRONIC")
            .jsonPath("voided").isEqualTo(true).jsonPath("version").isEqualTo(5);
    }

    @Test void pngPreviewIsPrivateUncachedAndPreservesServerDiagnostic() {
        byte[] png = {(byte) 0x89, 80, 78, 71};
        when(service.preview(actor, "one", "task", 1)).thenReturn(Mono.just(png));
        http.get().uri(TASKS + "/task/items/1/preview?callsignId=other").exchange().expectStatus().isOk()
            .expectHeader().contentType(MediaType.IMAGE_PNG).expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff").expectBody(byte[].class).isEqualTo(png);
        when(service.preview(actor, "one", "task", 2)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "当前账号无权读取任务")));
        http.get().uri(TASKS + "/task/items/2/preview").exchange().expectStatus().isForbidden()
            .expectHeader().contentType(MediaType.APPLICATION_JSON).expectBody().jsonPath("status").isEqualTo(403)
            .jsonPath("message").isEqualTo("当前账号无权读取任务");
    }

    @ParameterizedTest @ValueSource(strings = {"{", "", "null", "{\"version\":1.5}", "{\"version\":\"1\"}"})
    void malformedVersionBodiesNeverReachTaskOrCardServices(String body) {
        http.post().uri(TASKS + "/task/confirm").contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isBadRequest();
        http.post().uri(TASKS + "/task/cancel").contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isBadRequest();
        http.post().uri(CARD + "/void").contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service, cards);
    }

    @Test void nonIntegerPagingAndItemNumberHaveExplicitJsonErrors() {
        http.get().uri(TASKS + "?page=1.5").exchange().expectStatus().isBadRequest();
        http.get().uri(TASKS + "/task/items/NaN/preview").exchange().expectStatus().isBadRequest()
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(service, cards);
    }
    private static EqslSendModels.TaskView task() {
        return new EqslSendModels.TaskView("task", "one", 4L, "revision", EqslSendTask.State.DRAFT, null, "alice", Instant.EPOCH,
            null, null, new EqslSendModels.Counts(1, 1, 0, 0, 0, 0, 0, 0), false, true, false, false, true, EqslSendTask.Kind.BUILD);
    }
}
