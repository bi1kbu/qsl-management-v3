package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.bi1kbu.qsl.audit.AuditService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.QsoRecordTags;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.reactive.server.WebTestClient;

class CardInventoryEndpointTest {
    @ParameterizedTest
    @CsvSource({
        "GET, /cardbatches",
        "POST, /cardbatches",
        "GET, /cardbatches/audit-pending",
        "GET, /cardbatches/previous-batch",
        "PUT, /cardbatches/previous-batch",
        "POST, /cardbatches/previous-batch/retry-audit",
        "POST, /cardbatches/previous-batch/soft-delete"
    })
    void removedBatchRoutesNeverReachInventoryOrCreateAnImplicitBatch(String method, String path) {
        var access = mock(AccessControl.class);
        var callsigns = mock(CallsignService.class);
        var qsos = mock(QsoService.class);
        var cards = mock(CardService.class);
        var stock = mock(StockService.class);
        var audit = mock(AuditService.class);
        var http = WebTestClient.bindToRouterFunction(
            new QslEndpoint(access, callsigns, qsos, cards, stock, audit, mock(QsoRecordTags.class)).endpoint()).build();

        http.method(HttpMethod.valueOf(method)).uri("/instances/scope" + path).exchange()
            .expectStatus().isNotFound();

        verifyNoInteractions(access, callsigns, qsos, cards, stock, audit);
    }
}
