package com.bi1kbu.qsl.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditQuery;
import com.bi1kbu.qsl.audit.AuditService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.QsoRecordTags;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class AuditEndpointTest {
    private final AccessControl access = mock(AccessControl.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditService audit = mock(AuditService.class);
    private final AccessControl.Actor admin = new AccessControl.Actor("admin", true, true, true);
    private WebTestClient http;

    @BeforeEach
    void setup() {
        when(access.currentActor()).thenReturn(Mono.just(admin));
        http = WebTestClient.bindToRouterFunction(new QslEndpoint(access, callsigns, mock(QsoService.class),
            mock(CardService.class), mock(StockService.class), audit, mock(QsoRecordTags.class)).endpoint()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"date=2026-10-21&from=2026-10-20", "date=2026-10-21&to=2026-10-21",
        "date=2026-10-21&actor=alice", "date=2026-10-21&resource=Card", "date=2026-10-21&action=CREATE",
        "date=2026-10-21&callsignId=a", "from=2026-10-21", "from=2026-10-22&to=2026-10-21",
        "from=2026-10-21&to=2026-10-21&page=abc"})
    void rejectsMixedAndInvalidQueryContracts(String query) {
        http.get().uri("/audit?" + query).exchange().expectStatus().isBadRequest();
        verifyNoInteractions(audit);
    }

    @Test
    void legacyDateCallerKeepsSingleDateShapeAndItsExistingServicePath() {
        when(audit.forSite(admin, "2026-10-21", "card-a", 1, 20))
            .thenReturn(Mono.just(new AuditService.Page(LocalDate.of(2026, 10, 21), "UTC", List.of(), 1, 20, 0)));
        http.get().uri("/audit?date=2026-10-21&objectId=card-a").exchange().expectStatus().isOk()
            .expectBody().jsonPath("date").isEqualTo("2026-10-21").jsonPath("from").doesNotExist();
    }

    @Test
    void rangeRoutePassesExactFiltersWithoutWideningInstanceScope() {
        var query = AuditQuery.of("2026-09-01", "2026-10-21", null, "alice", "Card", "CREATE", "card-a", 2, 5);
        when(audit.forInstance(admin, "a", query)).thenReturn(Mono.just(new AuditService.RangePage(
            query.from(), query.to(), "UTC", List.of(), 2, 5, 0)));
        http.get().uri("/instances/a/audit?from=2026-09-01&to=2026-10-21&actor=alice&resource=Card&action=CREATE&objectId=card-a&page=2&size=5")
            .exchange().expectStatus().isOk().expectBody().jsonPath("from").isEqualTo("2026-09-01")
            .jsonPath("to").isEqualTo("2026-10-21").jsonPath("page").isEqualTo(2);
        verify(audit).forInstance(admin, "a", query);
    }

    @Test
    void summaryEndpointReturnsMetadataWithoutFieldValues() {
        var query = AuditQuery.of("2026-11-01", "2026-11-02", null, null, null, null, null, 1, 20);
        var at = java.time.Instant.parse("2026-11-02T00:00:00Z");
        var item = new com.bi1kbu.qsl.audit.AuditEntrySummary("audit-2026-11-02", 0, "event-a", at,
            at, "admin", "a", "Qso", "qso-a", "UPDATE", 2);
        when(audit.summaries(admin, "a", new com.bi1kbu.qsl.audit.AuditViewQuery(query, null, null, com.bi1kbu.qsl.audit.AuditViewQuery.Order.DESC))).thenReturn(Mono.just(new AuditService.SummaryPage(
            query.from(), query.to(), "UTC", List.of(item), 1, 20, 1, at, true, com.bi1kbu.qsl.audit.AuditViewQuery.Order.DESC)));
        http.get().uri("/instances/a/audit/view?from=2026-11-01&to=2026-11-02")
            .exchange().expectStatus().isOk().expectBody()
            .jsonPath("items[0].changeCount").isEqualTo(2)
            .jsonPath("items[0].changes").doesNotExist();
        http.get().uri("/audit/view?date=2026-11-02").exchange().expectStatus().isBadRequest();
    }

    @Test
    void detailRouteRequiresAnExplicitLocatorAndKeepsInstanceScope() {
        var event = new com.bi1kbu.qsl.audit.AuditEvent("event-a", java.time.Instant.parse("2026-10-21T00:00:00Z"),
            "admin", "a", "Qso", "qso-a", "CREATE", List.of());
        when(audit.detail(admin, "a", "audit-2026-10-21", 3, "event-a")).thenReturn(Mono.just(event));
        http.get().uri("/instances/a/audit/detail?shardName=audit-2026-10-21&entryIndex=3&eventId=event-a")
            .exchange().expectStatus().isOk().expectBody().jsonPath("id").isEqualTo("event-a");
        verify(audit).detail(admin, "a", "audit-2026-10-21", 3, "event-a");
        http.get().uri("/audit/detail?entryIndex=abc").exchange().expectStatus().isBadRequest();
    }

    @ParameterizedTest
    @ValueSource(strings = {"order=random", "fixedResource=Qso", "fixedObjectId=qso-a"})
    void invalidSummaryOrderOrPartialFixedScopeIsRejected(String extra) {
        http.get().uri("/audit/view?from=2026-11-01&to=2026-11-02&" + extra)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(audit);
    }

    @Test
    void auditInstancePickerDoesNotExposeSiteListToBusinessReaders() {
        when(access.currentActor()).thenReturn(Mono.just(new AccessControl.Actor("reader", false, true, true)));
        http.get().uri("/audit/instances").exchange().expectStatus().isForbidden();
        verifyNoInteractions(callsigns);
    }
}
