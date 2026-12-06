package com.bi1kbu.qsl.card;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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

class CardRecordsEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final CardRecordsQuery service = mock(CardRecordsQuery.class);
    private final Actor actor = new Actor("operator", false, false, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(
        new CardRecordsEndpoint(access, service).endpoint()).build();

    @BeforeEach
    void authenticate() {
        when(access.currentActor()).thenReturn(Mono.just(actor));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "deliveryForm=EMAIL", "deliveryForm=paper", "deliveryForm=",
        "page=bad", "page=1.5", "page=2147483648", "page=0", "size=0", "size=101",
        "deleted=1", "pending=TRUE", "released=0", "eyeballOnly=1"
    })
    void invalidFormPaginationOrBooleanNeverReachesQuery(String query) {
        http.get().uri("/instances/Scope-A/card-records?" + query).exchange()
            .expectStatus().isBadRequest()
            .expectHeader().contentType(MediaType.APPLICATION_JSON)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(400)
            .jsonPath("message").isNotEmpty();
        verifyNoInteractions(service);
    }

    @Test
    void listUsesPathScopeAndPreservesValidatedFilters() {
        var query = CardQuery.of("design-A", "MADE", "false", "VOIDED", 2, 10,
            "QSL", null, "TEST1");
        when(service.list(actor, "Scope-A", query, CardRecordsQuery.Form.ELECTRONIC, false, true))
            .thenReturn(Mono.just(new CardRecordsQuery.Records(List.of(), 2, 10, 0)));

        http.get().uri("/instances/Scope-A/card-records?callsignId=foreign"
                + "&deliveryForm=ELECTRONIC&page=2&size=10&cardDesignId=design-A&stage=MADE"
                + "&released=false&delivery=VOIDED&type=QSL&keyword=TEST1&deleted=false&pending=true")
            .exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("page").isEqualTo(2).jsonPath("size").isEqualTo(10)
            .jsonPath("items").isEmpty();

        verify(service).list(actor, "Scope-A", query, CardRecordsQuery.Form.ELECTRONIC, false, true);
    }

    @Test
    void qsoSummaryUsesBothPathIdentifiersWithoutQueryOverrides() {
        when(service.forQso(actor, "Scope-A", "Qso-A"))
            .thenReturn(Mono.just(new CardRecordsQuery.QsoCards(List.of())));

        http.get().uri("/instances/Scope-A/qsos/Qso-A/electronic-cards?callsignId=foreign&qsoId=other")
            .exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("items").isEmpty();

        verify(service).forQso(actor, "Scope-A", "Qso-A");
    }

    @Test
    void eyeballRecordsPassBothKindsFilterToTheScopedPaperQuery() {
        var query = CardQuery.page(1, 20).eyeballOnly(true);
        when(service.list(actor, "Scope-A", query, CardRecordsQuery.Form.PAPER, false, false))
            .thenReturn(Mono.just(new CardRecordsQuery.Records(List.of(), 1, 20, 0)));

        http.get().uri("/instances/Scope-A/card-records?deliveryForm=PAPER&eyeballOnly=true")
            .exchange().expectStatus().isOk().expectBody().jsonPath("total").isEqualTo(0);
        verify(service).list(actor, "Scope-A", query, CardRecordsQuery.Form.PAPER, false, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"card-records", "qsos/Qso-A/electronic-cards"})
    void queryForbiddenResponsePreservesStatusMessageAndNoStore(String suffix) {
        var denied = new ResponseStatusException(HttpStatus.FORBIDDEN, "无权读取本实例卡片");
        when(service.list(actor, "Scope-A", CardQuery.page(1, 20), null, false, false))
            .thenReturn(Mono.error(denied));
        when(service.forQso(actor, "Scope-A", "Qso-A")).thenReturn(Mono.error(denied));

        http.get().uri("/instances/Scope-A/" + suffix).exchange().expectStatus().isForbidden()
            .expectHeader().contentType(MediaType.APPLICATION_JSON)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("status").isEqualTo(403)
            .jsonPath("message").isEqualTo("无权读取本实例卡片");
    }
}
