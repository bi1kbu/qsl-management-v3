package com.bi1kbu.qsl.exportcsv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.received.ReceivedQuery;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class RecordCsvEndpointTest {
    private static final String PATH = "/instances/a/record-exports/";
    private final AccessControl access = mock(AccessControl.class);
    private final RecordCsvService service = mock(RecordCsvService.class);
    private final Actor reader = new Actor("reader", false, false, true);
    private final CsvExports.File file = new CsvExports.File("records.csv", "\uFEFF编号\r\n测试\r\n".getBytes(StandardCharsets.UTF_8));
    private WebTestClient http;

    @BeforeEach
    void setup() {
        when(access.currentActor()).thenReturn(Mono.just(reader));
        http = WebTestClient.bindToRouterFunction(new RecordCsvEndpoint(access, service).endpoint()).build();
    }

    @Test
    void qsoDownloadBindsAppliedFiltersDeletionAndSortButNeverUsesListPagination() {
        when(service.qsos(eq(reader), eq("a"), any(QsoQuery.class), eq(true))).thenReturn(Mono.just(file));
        http.get().uri(URI.create(PATH + "qsos?from=2026-01-01&to=2026-12-31&activityId=activity-a&band=20m&mode=ft8&call=bg4abc%2FP&keyword=BG4&tag=award&deleted=true&sortBy=CALL&order=ASC"))
            .exchange().expectStatus().isOk().expectHeader().contentType("text/csv;charset=UTF-8")
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Content-Disposition", "attachment; filename=\"records.csv\"")
            .expectBody(byte[].class).isEqualTo(file.bytes());
        var query = ArgumentCaptor.forClass(QsoQuery.class);
        verify(service).qsos(eq(reader), eq("a"), query.capture(), eq(true));
        assertThat(query.getValue().call()).isEqualTo("BG4ABC");
        assertThat(query.getValue().tag()).isEqualTo("award");
        assertThat(query.getValue().activityId()).isEqualTo("activity-a");
        assertThat(query.getValue().order().getOrderFor("callSubject").isAscending()).isTrue();
        assertThat(query.getValue().page()).isEqualTo(1);
    }

    @Test
    void receivedAndEyeballDownloadsBindTheirOwnListFilters() {
        when(service.receivedItems(eq(reader), eq("a"), any(ReceivedQuery.class), eq(false), eq("DATE"), eq("ASC")))
            .thenReturn(Mono.just(file));
        http.get().uri(URI.create(PATH + "received-items?kind=EYEBALL&number=R-000002&call=bg4abc%2FMM&from=2026-01-01&to=2026-12-31&keyword=ABC&sortBy=DATE&order=ASC"))
            .exchange().expectStatus().isOk();
        var query = ArgumentCaptor.forClass(ReceivedQuery.class);
        verify(service).receivedItems(eq(reader), eq("a"), query.capture(), eq(false), eq("DATE"), eq("ASC"));
        assertThat(query.getValue().sequence()).isEqualTo(2L);
        assertThat(query.getValue().call()).isEqualTo("BG4ABC");
        when(service.eyeballExchanges(reader, "a", EyeballExchange.Kind.OFFLINE, "ASC")).thenReturn(Mono.just(file));
        http.get().uri(PATH + "eyeball-exchanges?kind=OFFLINE&idOrder=ASC").exchange().expectStatus().isOk();
        verify(service).eyeballExchanges(reader, "a", EyeballExchange.Kind.OFFLINE, "ASC");
    }

    @ParameterizedTest
    @ValueSource(strings = {"qsos?deleted=maybe", "qsos?from=2026-13-01", "qsos?sortBy=bad",
        "received-items?kind=unknown", "received-items?deleted=maybe", "received-items?number=2", "eyeball-exchanges?kind=QSL",
        "qsos?page=1", "received-items?size=100", "eyeball-exchanges?page=2"})
    void invalidFiltersFailBeforeAnyExport(String suffix) {
        http.get().uri(PATH + suffix).exchange().expectStatus().isBadRequest()
            .expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @Test
    void nativeAccessFailureAndBusinessFailureStayJsonWithoutDownloadHeaders() {
        when(access.currentActor()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录")));
        http.get().uri(PATH + "qsos").exchange().expectStatus().isUnauthorized()
            .expectHeader().valueEquals("Cache-Control", "no-store").expectHeader().doesNotExist("Content-Disposition");
        verifyNoInteractions(service);
        when(access.currentActor()).thenReturn(Mono.just(reader));
        when(service.qsos(eq(reader), eq("a"), any(QsoQuery.class), eq(false)))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "授权已失效")));
        http.get().uri(PATH + "qsos").exchange().expectStatus().isForbidden()
            .expectHeader().contentType("application/json").expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("message").isEqualTo("授权已失效");
    }
}
