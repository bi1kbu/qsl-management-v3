package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class CardRecordWindowTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations operations = new CardOperations(maintenance);
    private final CardService service = new CardService(client, callsigns, mock(StockService.class), operations,
        mock(AuditWriter.class), mock(CardImageService.class), new QsoOperations(maintenance), new ReceivedOperations(maintenance), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Actor actor = new Actor("operator", false, false, true);
    private final CallsignInstance instance = new CallsignInstance();

    @BeforeEach
    void setUp() {
        operations.indexesReady();
        when(callsigns.requireCardAccessible(actor, "scope")).thenReturn(Mono.just(instance));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
    }

    @Test
    void windowUsesBusinessTimeIndexKeepsPhysicalFiltersAndReturnsFullCount() {
        var query = CardQuery.of("design", "MADE", "false", null, 3, 20, "QSL", null, "CALL");
        var card = card("card", "scope");
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            assertThat(page.getPageNumber()).isEqualTo(1); assertThat(page.getPageSize()).isEqualTo(60);
            assertThat(page.getSort()).isEqualTo(Sort.by(Sort.Order.desc("recordCreatedAt"), Sort.Order.asc("metadata.name")));
            assertThat(call.<ListOptions>getArgument(1).getFieldSelector().query())
                .isEqualTo(query.options("scope", false, false).getFieldSelector().query());
            return Mono.just(new ListResult<>(1, 60, 1000, List.of(card)));
        });
        var result = service.recordWindow(actor, "scope", query, 60).block();
        assertThat(result.items()).extracting(CardModels.CardListItem::cardId).containsExactly("card");
        assertThat(result.items().getFirst().delivery()).isEqualTo(CardQuery.Delivery.UNPACKED);
        assertThat(result.total()).isEqualTo(1000);
        verify(client, never()).listAll(eq(Card.class), any(), any());
    }

    @Test
    void scopeDefenseDoesNotExposeForeignCardAndPermissionFailureDoesNotQueryIndex() {
        var foreign = card("foreign", "other");
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(foreign))));
        assertThat(service.recordWindow(actor, "scope", CardQuery.page(1, 20), 20).block().items()).isEmpty();
        org.mockito.Mockito.clearInvocations(client);
        when(callsigns.requireCardAccessible(actor, "scope")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        status(403, () -> service.recordWindow(actor, "scope", CardQuery.page(1, 20), 20).block());
        verify(client, never()).listBy(eq(Card.class), any(), any());
    }

    @Test
    void physicalWindowCrossesHaloPageLimitAndKeepsItsExactRequestedPrefix() {
        var values = new ArrayList<Card>();
        for (int number = 0; number < 1200; number++) { values.add(card("paper-" + number, "scope")); }
        var requests = new ArrayList<PageRequest>();
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2); requests.add(page);
            int from = (page.getPageNumber() - 1) * page.getPageSize();
            int to = Math.min(from + page.getPageSize(), values.size());
            return Mono.just(new ListResult<>(page.getPageNumber(), page.getPageSize(), values.size(), values.subList(from, to)));
        });
        var result = service.recordWindow(actor, "scope", CardQuery.page(51, 20), 1020).block();
        assertThat(result.total()).isEqualTo(1200); assertThat(result.items()).hasSize(1020);
        assertThat(result.items().getLast().cardId()).isEqualTo("paper-1019");
        assertThat(requests).extracting(PageRequest::getPageNumber).containsExactly(1, 2);
        assertThat(requests).extracting(PageRequest::getPageSize).containsOnly(1000);
    }

    @Test
    void laterBatchFailureDoesNotReturnAnIncompleteSuccessfulWindow() {
        var first = new ArrayList<Card>();
        for (int number = 0; number < 1000; number++) { first.add(card("paper-" + number, "scope")); }
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(2);
            return page.getPageNumber() == 1 ? Mono.just(new ListResult<>(1, page.getPageSize(), 1200, first))
                : Mono.error(new IllegalStateException("second batch unavailable"));
        });
        status(503, () -> service.recordWindow(actor, "scope", CardQuery.page(51, 20), 1020).block());
    }

    @Test
    void indexFailuresRemainUnavailableAndDynamicDeliveryCannotUseBoundedPrefix() {
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("index unavailable")));
        status(503, () -> service.recordWindow(actor, "scope", CardQuery.page(1, 20), 20).block());
        assertThatThrownBy(() -> service.recordWindow(actor, "scope",
            CardQuery.of(null, null, null, "DISPATCHED", 1, 20), 20).block()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fullProjectionStillFiltersDynamicDeliveryAndKeepsOnlySummaries() {
        when(callsigns.cardPermissions(actor, instance)).thenReturn(Mono.just(new ApiModels.InstancePermissions(
            false, false, false, false, true, false, false, false, false, false, false, false, false)));
        var first = card("first", "scope"); var foreign = card("foreign", "other");
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.just(first, foreign));
        var result = service.recordProjection(actor, "scope",
            CardQuery.of(null, null, null, "UNPACKED", 1, 20), false, false).block();
        assertThat(result).extracting(CardModels.CardListItem::cardId).containsExactly("first");
        verify(client, never()).listBy(eq(Card.class), any(), any());
    }

    @Test
    void exportAppliesDynamicDeliveryBeforeItsBoundAndCapturesAssociationsWithoutReadingCurrentQsos() {
        when(callsigns.cardPermissions(actor, instance)).thenReturn(Mono.just(new ApiModels.InstancePermissions(
            false, false, false, false, true, false, false, false, false, false, false, false, false)));
        var dispatched = card("dispatched", "scope");
        dispatched.setPostalDelivery(new Card.PostalDelivery(Instant.EPOCH, null, List.of()));
        var one = card("one", "scope");
        var fields = mock(com.bi1kbu.qsl.qso.QsoFields.class);
        var s = one.getSpec();
        one.setSpec(new Card.Spec(s.callsignId(), s.cardDesignId(), s.designName(), List.of(
            new Card.QsoSnapshot("snapshot-qso", "activity", fields, "activity")), s.stage(), s.released(), s.deleted(),
            s.release(), s.deletion(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(dispatched, one, card("two", "scope"), card("three", "scope"), card("four", "scope")));
        var filter = CardQuery.of(null, null, null, "UNPACKED", 9, 1);
        var result = service.recordExportProjection(actor, "scope", filter, false, false, 3).block();
        assertThat(result).extracting(value -> value.summary().cardId()).containsExactly("one", "two", "three");
        assertThat(result.getFirst().snapshotQsoIds()).containsExactly("snapshot-qso");
        verify(client, never()).fetch(eq(com.bi1kbu.qsl.qso.Qso.class), any());
    }

    @Test
    void exportCannotReadHiddenCardsWithoutTheExistingDeletedCardPermission() {
        when(callsigns.cardPermissions(actor, instance)).thenReturn(Mono.just(new ApiModels.InstancePermissions(
            false, false, false, false, false, false, false, false, false, false, false, false, false)));
        status(403, () -> service.recordExportProjection(actor, "scope", CardQuery.page(1, 100), true, false, 5001).block());
        verify(client, never()).listAll(eq(Card.class), any(), any());
    }

    private static Card card(String id, String scope) {
        var card = new Card(); card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new Card.Spec(scope, "design", "卡款", List.of(), Card.Stage.MADE, false, false,
            null, null, "operator", Instant.EPOCH, "operator", Instant.EPOCH));
        return card;
    }
    private static void status(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
