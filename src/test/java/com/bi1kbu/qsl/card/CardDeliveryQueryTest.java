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
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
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

class CardDeliveryQueryTest {
    private static final String INSTANCE = "instance-a";
    private static final Instant NOW = Instant.parse("2026-10-26T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final CardService service = new CardService(client, callsigns, mock(StockService.class),
        operations, mock(AuditWriter.class), new CardImageService(client), new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance()), com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Actor actor = new Actor("alice", false, true, true);
    private final CallsignInstance instance = new CallsignInstance();

    @BeforeEach
    void ready() {
        when(callsigns.requireCardAccessible(any(Actor.class), any(String.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireCardContinuation(any(Actor.class), any(String.class)))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1),
                com.bi1kbu.qsl.callsign.PermissionNode.P03));
        when(callsigns.requireCardManagement(any(Actor.class), any(String.class)))
            .thenAnswer(call -> callsigns.requireManagement(call.getArgument(0), call.getArgument(1),
                com.bi1kbu.qsl.callsign.PermissionNode.P03));
        when(callsigns.requireCardAuditRecovery(any(Actor.class), any(String.class)))
            .thenAnswer(call -> callsigns.requireAuditRecovery(call.getArgument(0), call.getArgument(1),
                com.bi1kbu.qsl.callsign.PermissionNode.P03));
        when(callsigns.cardPermissions(any(Actor.class), any(CallsignInstance.class)))
            .thenAnswer(call -> callsigns.permissions(call.getArgument(0), call.getArgument(1)));
        operations.indexesReady();
        when(callsigns.requireAccessible(actor, INSTANCE)).thenReturn(Mono.just(instance));
        when(callsigns.permissions(actor, instance)).thenReturn(Mono.just(permissions(true)));
    }

    @Test
    void listReportsParcelFactsForEachConfirmationGroupAndPendingReturn() {
        var cards = List.of(card("unpacked", false), card("awaiting", false),
            card("dispatched", false), card("received", false), card("returning", false));
        listPage(cards);
        parcels(parcel("parcel-a", null, null, group("group-a", List.of("awaiting"), false)),
            parcel("parcel-b", dispatch(), null,
                group("group-b1", List.of("dispatched"), false),
                group("group-b2", List.of("received"), true)),
            parcel("parcel-c", null, returnTask("returning"),
                group("group-c", List.of("returning"), false)));

        var result = service.list(actor, INSTANCE, 1, 20).block();

        assertThat(result.total()).isEqualTo(5);
        assertThat(result.items()).extracting(CardModels.CardListItem::delivery).containsExactly(
            CardQuery.Delivery.UNPACKED, CardQuery.Delivery.AWAITING_DISPATCH,
            CardQuery.Delivery.DISPATCHED, CardQuery.Delivery.RECEIVED,
            CardQuery.Delivery.OPERATION_PENDING);
        assertThat(result.items()).extracting(CardModels.CardListItem::cardId)
            .containsExactly("unpacked", "awaiting", "dispatched", "received", "returning");
    }

    @Test
    void deliveryFiltersBeforePaginationAndKeepsBaseCardConditions() {
        var cards = List.of(card("unpacked-a", false), card("awaiting", false),
            card("unpacked-b", false), card("received", false));
        allCards(cards);
        parcels(parcel("parcel-a", null, null, group("g-a", List.of("awaiting"), false)),
            parcel("parcel-b", dispatch(), null, group("g-b", List.of("received"), true)));

        var result = service.list(actor, INSTANCE,
            CardQuery.of("design-a", "MADE", "false", "UNPACKED", 2, 1)).block();

        assertThat(result.total()).isEqualTo(2);
        assertThat(result.items()).extracting(CardModels.CardListItem::cardId)
            .containsExactly("unpacked-b");
        assertThat(result.items().getFirst().delivery()).isEqualTo(CardQuery.Delivery.UNPACKED);
        verify(client, never()).listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class));
    }

    @Test
    void returnTaskStillMarksCardWhenItHasLeftConfirmationGroup() {
        allCards(List.of(card("returning", false)));
        parcels(parcel("parcel-a", null, returnTask("returning"),
            group("group-a", List.of(), false)));

        var result = service.list(actor, INSTANCE,
            CardQuery.of(null, null, null, "OPERATION_PENDING", 1, 20)).block();

        assertThat(result.total()).isEqualTo(1);
        assertThat(result.items().getFirst().delivery()).isEqualTo(CardQuery.Delivery.OPERATION_PENDING);
    }

    @Test
    void deniedInstanceAndHiddenListNeverReadParcelFacts() {
        when(callsigns.requireAccessible(actor, INSTANCE)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "失权")));
        status(403, () -> service.list(actor, INSTANCE, CardQuery.page(1, 20)).block());
        verify(client, never()).listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class));

        when(callsigns.requireAccessible(actor, INSTANCE)).thenReturn(Mono.just(instance));
        when(callsigns.permissions(actor, instance)).thenReturn(Mono.just(permissions(false)));
        status(403, () -> service.deleted(actor, INSTANCE,
            CardQuery.of(null, null, null, "UNPACKED", 1, 20)).block());
        verify(client, never()).listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class));
    }

    @Test
    void malformedGroupDuplicateMembershipAndReadFailureAreUnavailable() {
        allCards(List.of(card("card-a", false)));
        parcels(parcel("parcel-a", null, null,
            new Parcel.ConfirmationGroup("bad", "instance-b", "S", "R", List.of("card-a"), "t", null)));
        status(503, () -> service.list(actor, INSTANCE,
            CardQuery.of(null, null, null, "UNPACKED", 1, 20)).block());

        parcels(parcel("parcel-a", null, null, group("g1", List.of("card-a"), false),
            group("g2", List.of("card-a"), true)));
        status(503, () -> service.list(actor, INSTANCE,
            CardQuery.of(null, null, null, "RECEIVED", 1, 20)).block());

        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index unavailable")));
        status(503, () -> service.list(actor, INSTANCE,
            CardQuery.of(null, null, null, "UNPACKED", 1, 20)).block());

        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("card index unavailable")));
        status(503, () -> service.list(actor, INSTANCE,
            CardQuery.of(null, null, null, "UNPACKED", 1, 20)).block());
    }

    private void listPage(List<Card> cards) {
        when(client.listBy(eq(Card.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, cards.size(), cards)));
    }

    private void allCards(List<Card> cards) {
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.fromIterable(cards));
    }

    private void parcels(Parcel... items) {
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.fromArray(items));
    }

    private static Card card(String id, boolean deleted) {
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new Card.Spec(INSTANCE, "design-a", "测试卡款", List.of(),
            Card.Stage.MADE, false, deleted, null, null, "alice", NOW, "alice", NOW));
        return card;
    }

    private static Parcel parcel(String id, Parcel.Dispatch dispatch, Parcel.Removal task,
                                 Parcel.ConfirmationGroup... groups) {
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata(id));
        parcel.setSpec(new Parcel.Spec(null, "digest", List.of(groups), dispatch,
            "alice", NOW, "alice", NOW));
        if (task != null) {
            parcel.setRemovals(List.of(task));
            parcel.setAssignments(List.of(new Parcel.Assignment(task.cardId(), groups[0].groupId())));
            parcel.setPendingAudit(new com.bi1kbu.qsl.audit.AuditEvent("pending", NOW, "alice", INSTANCE, "Parcel", id, "REMOVE_CARD",
                List.of(new com.bi1kbu.qsl.audit.AuditEvent.Change("movementRequestId", null, task.requestId()))));
        }
        return parcel;
    }

    private static Parcel.ConfirmationGroup group(String id, List<String> cardIds, boolean received) {
        return new Parcel.ConfirmationGroup(id, INSTANCE, "S", "R", cardIds, "token",
            received ? new Parcel.Receipt("LINK", NOW) : null);
    }

    private static Parcel.Dispatch dispatch() {
        return new Parcel.Dispatch("POST", null, "alice", NOW);
    }

    private static Parcel.Removal returnTask(String cardId) {
        return new Parcel.Removal("request", cardId, 1L, 1L, "alice", NOW);
    }

    private static ApiModels.InstancePermissions permissions(boolean hidden) {
        return new ApiModels.InstancePermissions(false, false, false, false, false, false,
            false, false, hidden, false, false, false, false);
    }

    private static void status(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
