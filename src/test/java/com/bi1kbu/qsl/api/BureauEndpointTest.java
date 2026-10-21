package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.reference.BureauModels;
import com.bi1kbu.qsl.reference.BureauService;
import com.bi1kbu.qsl.security.AccessControl;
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

class BureauEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final BureauService service = mock(BureauService.class);
    private final AccessControl.Actor actor = new AccessControl.Actor("operator", false, false, true);
    private WebTestClient http;

    @BeforeEach
    void setUp() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
        http = WebTestClient.bindToRouterFunction(new BureauEndpoint(access, service).endpoint()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/bureaus?page=0", "/bureaus?page=1.5", "/bureaus?size=101",
        "/bureaus?size=0", "/bureaus?deleted=wrong", "/bureaus?enabled=1", "/bureaus?enabled=",
        "/bureaus/choices?page=-1", "/bureaus/choices?size=101"})
    void rejectsUnboundedOrInvalidFiltersBeforeBusinessQueries(String path) {
        http.get().uri(path).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400);
        verifyNoInteractions(service);
    }

    @Test
    void listReturnsServerCapabilityAndExplicitFilters() {
        when(service.list(actor, "北京", false, true, 2, 100))
            .thenReturn(Mono.just(new BureauModels.Page(List.of(), 2, 100, 0, false)));
        http.get().uri(builder -> builder.path("/bureaus").queryParam("query", "北京")
                .queryParam("enabled", false).queryParam("deleted", true)
                .queryParam("page", 2).queryParam("size", 100).build())
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("canManage").isEqualTo(false).jsonPath("size").isEqualTo(100);
        verify(service).list(actor, "北京", false, true, 2, 100);
    }

    @Test
    void choicesUsesItsOwnRouteInsteadOfAnIdAndRemainsPaginated() {
        when(service.choices(actor, null, 1, 20))
            .thenReturn(Mono.just(new BureauModels.Page(List.of(), 1, 20, 0, false)));
        http.get().uri("/bureaus/choices").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verify(service).choices(actor, null, 1, 20);
        verifyNoMoreInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "{", "{\"version\":1}",
        "{\"version\":1,\"enabled\":false}", "{\"version\":1.5,\"deleted\":true}"})
    void missingOrMalformedDeletedStateCannotAccidentallyRestore(String json) {
        http.post().uri("/bureaus/id/state").contentType(MediaType.APPLICATION_JSON).bodyValue(json)
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyExplicitDeletedBooleanReachesService(boolean deleted) {
        var state = new BureauModels.State(1L, deleted);
        when(service.state(actor, "id", state))
            .thenReturn(Mono.error(InputText.invalid("进入业务校验")));
        http.post().uri("/bureaus/id/state").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"version\":1,\"deleted\":" + deleted + "}").exchange()
            .expectStatus().isBadRequest().expectBody().jsonPath("message").isEqualTo("进入业务校验");
        verify(service).state(actor, "id", state);
    }

    @Test
    void localDateTimeWithoutUtcOffsetIsRejectedInsteadOfGuessingTimezone() {
        http.post().uri("/bureaus").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"verifiedAt\":\"2026-10-21T12:34:56\"}")
            .exchange().expectStatus().isBadRequest().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void unknownRecordAndCurrentRoleDenialsPreserveTheirStatus() {
        when(service.get(actor, "missing")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "正式卡片局不存在")));
        http.get().uri("/bureaus/missing").exchange().expectStatus().isNotFound();
        when(access.currentActor()).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.post().uri("/bureaus").contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isUnauthorized()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verify(service).get(actor, "missing");
        verifyNoMoreInteractions(service);
    }
}
