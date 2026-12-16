package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class CardCsvExportEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final CardCsvExportService service = mock(CardCsvExportService.class);
    private final Actor actor = new Actor("reader", false, false, true);
    private final WebTestClient http = WebTestClient.bindToRouterFunction(new CardCsvExportEndpoint(access, service).endpoint()).build();
    private static final String PATH = "/instances/scope/record-exports/";

    @BeforeEach void setup() { when(access.currentActor()).thenReturn(Mono.just(actor)); }

    @Test void cardDownloadRetainsAllListFiltersButUsesOnlyThePathScope() {
        var filter = CardQuery.of("design", "MADE", "false", "RECEIVED", 1, 100, "EYEBALL_OFFLINE", "exchange", "BG1ABC/P")
            .orderedById("ASC").eyeballOnly(true);
        byte[] bytes = "\ufeff卡号\r\ncard\r\n".getBytes(StandardCharsets.UTF_8);
        when(service.cards(actor, "scope", filter, CardRecordsQuery.Form.PAPER, true, true, false))
            .thenReturn(Mono.just(new CsvExports.File("cards.csv", bytes)));
        http.get().uri(java.net.URI.create(PATH + "cards?callsignId=other&cardDesignId=design&stage=MADE&released=false&delivery=RECEIVED"
            + "&type=EYEBALL_OFFLINE&exchangeId=exchange&keyword=BG1ABC%2FP&idOrder=ASC&eyeballOnly=true"
            + "&deliveryForm=PAPER&deleted=true&pending=true")).exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Content-Type", "text/csv;charset=UTF-8")
            .expectHeader().value("Content-Disposition", value -> assertThat(value).contains("attachment", "cards.csv"))
            .expectBody(byte[].class).isEqualTo(bytes);
        verify(service).cards(actor, "scope", filter, CardRecordsQuery.Form.PAPER, true, true, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=1", "size=5000", "deleted=yes", "pending=1", "unsentOnly=invalid",
        "deliveryForm=unknown", "type=UNKNOWN", "idOrder=unknown"})
    void invalidOrPaginatedCardRequestsCannotReachExport(String query) {
        http.get().uri(PATH + "cards?" + query).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test void preissuedUsesItsOwnWholePendingSelection() {
        when(service.preissued(actor, "scope")).thenReturn(Mono.just(new CsvExports.File("preissued.csv", new byte[] {1})));
        http.get().uri(PATH + "preissued-cards").exchange().expectStatus().isOk();
        verify(service).preissued(actor, "scope");
    }

    @Test void forbiddenAndUnavailableFailuresReturnUncachedJsonInsteadOfPartialCsv() {
        when(service.cards(eq(actor), eq("scope"), any(), any(), anyBoolean(), anyBoolean(), anyBoolean()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "无权读取")))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "导出读取暂不可用")));
        http.get().uri(PATH + "cards").exchange().expectStatus().isForbidden()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        http.get().uri(PATH + "cards").exchange().expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("导出读取暂不可用");
    }

    @Test void anonymousRequestsCannotReachEitherExport() {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED)));
        http.get().uri(PATH + "cards").exchange().expectStatus().isUnauthorized();
        http.get().uri(PATH + "preissued-cards").exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(service);
    }
}
