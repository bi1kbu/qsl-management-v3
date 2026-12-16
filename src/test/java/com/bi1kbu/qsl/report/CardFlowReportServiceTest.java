package com.bi1kbu.qsl.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.parcel.ParcelCardRelations.DispatchFact;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class CardFlowReportServiceTest {
    private static final String SCOPE = "instance-a";
    private static final Instant NOW = Instant.parse("2026-03-02T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cards = new CardOperations(maintenance);
    private final ReceivedOperations received = new ReceivedOperations(maintenance);
    private final CardFlowReportService service = new CardFlowReportService(client, callsigns, cards, received);
    private final Actor actor = new Actor("manager", false, true, true);

    @BeforeEach void ready() {
        cards.indexesReady();
        received.indexesReady();
        when(callsigns.requireCardManagement(actor, SCOPE)).thenReturn(Mono.just(new CallsignInstance()));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
    }

    @Test void countsEveryDeliveryAndEveryReceivedCardIncludingDeletedAndVoidedHistory() {
        var posted = card("posted");
        var handover = card("handed-over");
        handover.setSpec(handover.getSpec().deletedBy("manager", NOW));
        handover.setVoiding(new Card.Voiding(1L, "补制", "manager", NOW));
        handover.setHandover(new Card.Handover(Card.HandoverStatus.HANDED_OVER,
            "2026-01-31", "23:59", "manager", NOW));
        var migrated = card("migrated");
        migrated.setPostalDelivery(new Card.PostalDelivery(null, null, List.of()));
        var unknownHandover = card("unknown-handover");
        unknownHandover.setHandover(new Card.Handover(Card.HandoverStatus.UNKNOWN, null, null, null, null));
        var receivedOne = received("received-1", ReceivedItem.Kind.QSL, "2026-01-20");
        var receivedTwo = received("received-2", ReceivedItem.Kind.EYEBALL, "2026-01-20");
        receivedTwo.setSoftDeleted(true);
        var report = CardFlowReportService.calculate(SCOPE, period(),
            List.of(posted, handover, migrated, unknownHandover),
            List.of(receivedOne, receivedTwo, received("unknown", ReceivedItem.Kind.QSL, null),
                received("souvenir", ReceivedItem.Kind.OTHER, "2026-01-20")),
            List.of(new DispatchFact("original", "posted", Instant.parse("2026-01-15T00:00:00Z")),
                new DispatchFact("resend", "posted", Instant.parse("2026-02-15T00:00:00Z")),
                new DispatchFact("migrated-resend", "migrated", Instant.parse("2026-02-20T00:00:00Z"))));

        assertThat(report.months()).containsExactly(new CardFlowReportService.Month("2026-01", 2, 2),
            new CardFlowReportService.Month("2026-02", 2, 0), new CardFlowReportService.Month("2026-03", 0, 0));
        assertThat(report.unknownSentDate()).isEqualTo(1);
        assertThat(report.unknownReceivedDate()).isEqualTo(1);
    }

    @Test void usesUtcMonthAndKeepsUnknownDatesOutsideTheSelectedRange() {
        var value = card("card-a");
        value.setPostalDelivery(new Card.PostalDelivery(Instant.parse("2026-02-01T00:30:00+01:00"), null, List.of()));
        value.setHandover(new Card.Handover(Card.HandoverStatus.HANDED_OVER, null, null, "manager", NOW));
        var report = CardFlowReportService.calculate(SCOPE, period(), List.of(value),
            List.of(received("before", ReceivedItem.Kind.QSL, "2025-12-31"),
                received("unknown", ReceivedItem.Kind.QSL, null)), List.of());
        assertThat(report.months().getFirst()).isEqualTo(new CardFlowReportService.Month("2026-01", 1, 0));
        assertThat(report.unknownSentDate()).isEqualTo(1);
        assertThat(report.unknownReceivedDate()).isEqualTo(1);
    }

    @Test void missingDateIsNotFilledFromCreationOrReceiptConfirmation() {
        var value = card("card-a");
        value.setPostalDelivery(new Card.PostalDelivery(null, new Card.PostalReceipt(null, null, "manager", NOW), List.of()));
        var report = CardFlowReportService.calculate(SCOPE, period(), List.of(value),
            List.of(received("received-a", ReceivedItem.Kind.QSL, null)), List.of());
        assertThat(report.months()).allMatch(month -> month.sent() == 0 && month.received() == 0);
        assertThat(report.unknownSentDate()).isEqualTo(1);
        assertThat(report.unknownReceivedDate()).isEqualTo(1);
    }

    @Test void refusesMalformedStoredDateInsteadOfTreatingItAsUnknown() {
        assertStatus(503, () -> CardFlowReportService.calculate(SCOPE, period(), List.of(),
            List.of(received("bad", ReceivedItem.Kind.QSL, "2026-02-30")), List.of()));
    }

    @Test void refusesUnresolvedAuditAndUnexpectedInstanceData() {
        var item = received("pending", ReceivedItem.Kind.QSL, "2026-02-01");
        item.setPendingAudit(new AuditEvent("event", NOW, "manager", SCOPE, "ReceivedItem", "pending", "EDIT", List.of()));
        assertStatus(503, () -> CardFlowReportService.calculate(SCOPE, period(), List.of(), List.of(item), List.of()));
        assertStatus(503, () -> CardFlowReportService.calculate("another", period(), List.of(card("foreign")), List.of(), List.of()));
        assertStatus(503, () -> CardFlowReportService.calculate(SCOPE, period(), List.of(), List.of(),
            List.of(new DispatchFact("parcel", "missing", NOW))));
    }

    @Test void rejectsDuplicatedShipmentFactsRatherThanDoubleCounting() {
        var fact = new DispatchFact("parcel", "card-a", NOW);
        assertStatus(503, () -> CardFlowReportService.calculate(SCOPE, period(), List.of(card("card-a")),
            List.of(), List.of(fact, fact)));
    }

    @Test void defaultsToTwelveMonthsAndAllowsExactlyOneHundredTwentyMonths() {
        var range = CardFlowReportService.Period.parse(null, null, YearMonth.of(2026, 12));
        assertThat(range.from()).isEqualTo(YearMonth.of(2026, 1));
        assertThat(range.to()).isEqualTo(YearMonth.of(2026, 12));
        assertThat(CardFlowReportService.Period.parse("2017-01", "2026-12", YearMonth.of(2026, 12)).from())
            .isEqualTo(YearMonth.of(2017, 1));
        assertThat(CardFlowReportService.Period.parse(null, "2025-05", YearMonth.of(2026, 12)).from())
            .isEqualTo(YearMonth.of(2024, 6));
    }

    @ParameterizedTest
    @CsvSource({"2026-13,2026-12", "2026-2,2026-12", "0000-01,2026-12", "2026-02,2026-01",
        "2016-12,2026-12", "2026-01-01,2026-12"})
    void rejectsInvalidAndOversizedPeriods(String from, String to) {
        assertStatus(400, () -> service.get(actor, SCOPE, from, to).block());
        verifyNoInteractions(callsigns);
    }

    @Test void requiresCurrentManagementBeforeReadingAnyBusinessObjects() {
        when(callsigns.requireCardManagement(actor, SCOPE))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理权限")));
        assertStatus(403, () -> service.get(actor, SCOPE, "2026-01", "2026-03").block());
        verifyNoInteractions(client);
    }

    @Test void propagatesStorageFailureAndUnavailableIndexesInsteadOfReturningZero() {
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("storage failure")));
        assertStatus(503, () -> service.get(actor, SCOPE, "2026-01", "2026-03").block());
        cards.indexesStopped();
        assertStatus(503, () -> service.get(actor, SCOPE, "2026-01", "2026-03").block());
    }

    @Test void emptyStoreProducesEverySelectedMonthWithZeroCounts() {
        var report = service.get(actor, SCOPE, "2026-01", "2026-03").block();
        assertThat(report.months()).containsExactly(new CardFlowReportService.Month("2026-01", 0, 0),
            new CardFlowReportService.Month("2026-02", 0, 0), new CardFlowReportService.Month("2026-03", 0, 0));
    }

    private static CardFlowReportService.Period period() {
        return CardFlowReportService.Period.parse("2026-01", "2026-03", YearMonth.of(2026, 3));
    }

    private static Card card(String id) {
        var value = new Card();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new Card.Spec(SCOPE, "design", "卡款", List.of(), Card.Stage.MADE,
            false, false, null, null, "manager", NOW, "manager", NOW));
        return value;
    }

    private static ReceivedItem received(String id, ReceivedItem.Kind kind, String date) {
        var value = new ReceivedItem();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new ReceivedItem.Spec(SCOPE, 1L, new ReceivedFields(kind, "BG1ABC", date, null, null),
            "manager", NOW, "manager", NOW));
        return value;
    }

    private static void assertStatus(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
