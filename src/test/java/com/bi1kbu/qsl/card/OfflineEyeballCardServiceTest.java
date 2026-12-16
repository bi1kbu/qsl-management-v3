package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.parcel.CardPacking;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class OfflineEyeballCardServiceTest {
    private static final String INSTANCE = "instance-a";
    private static final String EXCHANGE = "offline-a";
    private static final String DESIGN = "design-a";
    private static final Instant AT = Instant.parse("2026-10-26T01:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final StockService stock = mock(StockService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = mock(CardImageService.class);
    private final CardService service = new CardService(client, callsigns, stock, operations,
        audit, images, new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance()), com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor bob = new Actor("bob", false, true, true);
    private final Map<String, Card> cards = new HashMap<>();
    private final Map<String, EyeballExchange> exchanges = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final EyeballFields fields = new EyeballFields("BI1KBU/P", "BG4ABC/P",
        "2026-10-26", "00:34", "上海", "交换留言");

    @BeforeEach
    void storage() {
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
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(INSTANCE));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "activity-a", true,
            false, "alice", AT, "alice", AT, null, 0));
        for (var actor : List.of(alice, bob)) {
            when(callsigns.requireAccessible(actor, INSTANCE)).thenReturn(Mono.just(instance));
            when(callsigns.requireOperation(actor, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
            when(callsigns.requireManagement(actor, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
            when(callsigns.requireAuditRecovery(actor, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
        }
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(Mono.just(
            new ApiModels.InstancePermissions(true, true, true, true, true, true, true,
                true, true, true, true, true, true)));
        when(images.view(null)).thenReturn(Mono.empty());
        var source = new EyeballExchange();
        source.setMetadata(RequestIdentity.metadata(EXCHANGE));
        source.getMetadata().setVersion(7L);
        source.setSpec(new EyeballExchange.Spec(INSTANCE, null, fields, "alice", AT, "alice", AT));
        source.setOffline(new EyeballExchange.Offline("上海台聚", EyeballExchange.Giving.UNKNOWN,
            EyeballExchange.Giving.UNKNOWN, "独立历史说明"));
        exchanges.put(EXCHANGE, source);
        when(client.fetch(eq(EyeballExchange.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(exchanges.get(call.getArgument(1)), EyeballExchange.class)));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(cards.get(call.getArgument(1)), Card.class)));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(cards.values().stream()
                .filter(card -> INSTANCE.equals(card.getSpec().callsignId()) && !card.getSpec().deleted())
                .map(card -> copy(card, Card.class)).toList())));
        when(client.countBy(eq(Card.class), any(ListOptions.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> count(call.getArgument(1))));
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata("design-a"));
        design.setSpec(new CardDesign.Spec(INSTANCE, "眼球兼用卡", new CardDesign.Usages(true, true, true),
            null, true, false, 1L, 180L, "alice", AT, "alice", AT));
        when(stock.forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_OFFLINE))
            .thenReturn(Mono.just(new StockService.CardStock(design)));
        when(client.create(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), 1L)));
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Card card = call.getArgument(0);
            return persist(card, card.getMetadata().getVersion() + 1);
        }));
        successfulAudit();
    }

    @Test
    void threeCardsAllowOnlyOnePhysicalHandoverAndKeepIndependentGivingStatements() {
        var first = make(create());
        var second = make(create());
        var third = create();
        var sourceBefore = copy(exchanges.get(EXCHANGE), EyeballExchange.class);
        var handed = service.recordHandover(alice, INSTANCE, first.cardId(), hand(first.version())).block();
        assertThat(handed.handover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertThat(handed.handover().date()).isEqualTo("2026-10-27");
        assertThat(handed.handover().time()).isEqualTo("01:02:03");
        assertThat(handed.eyeball().fields().exchangeDate()).isEqualTo("2026-10-26");
        assertThat(service.get(alice, INSTANCE, second.cardId()).block()).isEqualTo(second);
        assertThat(service.get(alice, INSTANCE, third.cardId()).block()).isEqualTo(third);
        assertThat(service.eyeballSummary(alice, INSTANCE, EXCHANGE).block())
            .isEqualTo(new CardModels.EyeballCardSummary(EXCHANGE, 3, 2, 1, 0, 0, 0));
        assertThat(JsonUtils.objectToJson(exchanges.get(EXCHANGE))).isEqualTo(JsonUtils.objectToJson(sourceBefore));
        verify(stock, org.mockito.Mockito.times(3)).forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_OFFLINE);
        verify(client, never()).create(any(Parcel.class));
        verify(client, never()).update(any(EyeballExchange.class));
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @Test
    void sourceOccasionAndGivingChangesNeverRewriteAnExistingCardAndCardEditsNeverRewriteSource() {
        var command = request();
        var card = service.createEyeball(alice, INSTANCE, command).block();
        assertThat(card.type()).isEqualTo(Card.Type.EYEBALL_OFFLINE);
        assertThat(card.handover().status()).isEqualTo(Card.HandoverStatus.NOT_HANDED_OVER);
        var source = exchanges.get(EXCHANGE);
        source.setOffline(new EyeballExchange.Offline("北京台聚", EyeballExchange.Giving.GIVEN,
            EyeballExchange.Giving.NOT_GIVEN, "来源更正"));
        source.getMetadata().setVersion(8L);
        assertThat(service.createEyeball(alice, INSTANCE, command).block()).isEqualTo(card);
        assertThat(service.get(alice, INSTANCE, card.cardId()).block().eyeball().occasion()).isEqualTo("上海台聚");
        var edited = service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), fields, "卡面场合更正")).block();
        assertThat(edited.eyeball().occasion()).isEqualTo("卡面场合更正");
        assertThat(source.getOffline().occasion()).isEqualTo("北京台聚");
        assertStatus(400, () -> service.editEyeball(alice, INSTANCE, edited.cardId(),
            new CardModels.EditEyeball(edited.version(), fields, " ")).block());
    }

    @Test
    void unknownCanBeVerifiedAsNotHandedThenEditedAndReleasedWithoutLosingHistoricalSnapshot() {
        var created = create();
        var unknown = service.recordHandover(alice, INSTANCE, created.cardId(),
            change(created.version(), Card.HandoverStatus.UNKNOWN)).block();
        assertFrozen(unknown);
        var confirmedNot = service.recordHandover(alice, INSTANCE, unknown.cardId(),
            change(unknown.version(), Card.HandoverStatus.NOT_HANDED_OVER)).block();
        var edited = service.editEyeball(alice, INSTANCE, confirmedNot.cardId(),
            new CardModels.EditEyeball(confirmedNot.version(), fields, "核实后的场合")).block();
        var released = service.release(alice, INSTANCE, edited.cardId(),
            new CardModels.ChangeCard(edited.version())).block();
        assertThat(released.eyeball()).isEqualTo(edited.eyeball());
        assertThat(released.currentExchangeId()).isNull();
        assertThat(service.eyeballSummary(alice, INSTANCE, EXCHANGE).block())
            .isEqualTo(new CardModels.EyeballCardSummary(EXCHANGE, 0, 0, 0, 0, 1, 0));
        assertStatus(409, () -> service.recordHandover(alice, INSTANCE, released.cardId(),
            change(released.version(), Card.HandoverStatus.UNKNOWN)).block());
    }

    @Test
    void verifyingUnknownHistoricalHandoverDoesNotInventPreviousActorOrTime() {
        var created = create();
        var stored = cards.get(created.cardId());
        stored.setHandover(new Card.Handover(Card.HandoverStatus.UNKNOWN, null, null, null, null));
        var confirmed = service.recordHandover(alice, INSTANCE, created.cardId(),
            change(created.version(), Card.HandoverStatus.NOT_HANDED_OVER)).block();
        assertThat(confirmed.handover().status()).isEqualTo(Card.HandoverStatus.NOT_HANDED_OVER);
        assertThat(confirmed.handover().actor()).isEqualTo("alice");
        assertThat(confirmed.handover().at()).isNotNull();
        var event = events.values().stream().filter(value -> value.action().equals("RECORD_HANDOVER")).findFirst().orElseThrow();
        assertThat(event.changes()).filteredOn(value -> value.field().equals("handover.at"))
            .singleElement().satisfies(value -> {
                assertThat(value.before()).isNull();
                assertThat(value.after()).isEqualTo(confirmed.handover().at().toString());
            });
    }

    @Test
    void unknownHistoryCanCompleteProductionAndThenBeVerifiedAsHandedOver() {
        var card = create();
        var unknown = service.recordHandover(alice, INSTANCE, card.cardId(), change(card.version(), Card.HandoverStatus.UNKNOWN)).block();
        assertThat(service.actions(alice, INSTANCE, card.cardId()).block().allowed()).contains("COMPLETE")
            .doesNotContain("EDIT", "PACK", "RELEASE", "CONFIRM_HANDOVER");
        assertStatus(409, () -> service.recordHandover(alice, INSTANCE, unknown.cardId(), hand(unknown.version())).block());
        var made = make(unknown);
        assertThat(made.handover()).isEqualTo(unknown.handover());
        var handed = service.recordHandover(alice, INSTANCE, made.cardId(), hand(made.version())).block();
        assertThat(handed.handover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertThat(service.eyeballSummary(alice, INSTANCE, EXCHANGE).block())
            .isEqualTo(new CardModels.EyeballCardSummary(EXCHANGE, 1, 0, 1, 0, 0, 0));
    }

    @Test
    void unmadeCardRejectsActualHandoverAndStaleVersionCannotChangeState() {
        var card = create();
        assertStatus(409, () -> service.recordHandover(alice, INSTANCE, card.cardId(), hand(card.version())).block());
        assertStatus(409, () -> service.recordHandover(alice, INSTANCE, card.cardId(),
            change(card.version() + 1, Card.HandoverStatus.UNKNOWN)).block());
        assertThat(service.get(alice, INSTANCE, card.cardId()).block()).isEqualTo(card);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-date", "missing-time", "invalid-date", "invalid-time"})
    void actualHandoverRequiresAValidUtcDateAndTime(String fault) {
        var made = make(create());
        String date = fault.equals("missing-date") ? null : fault.equals("invalid-date") ? "2026-02-30" : "2026-10-27";
        String time = fault.equals("missing-time") ? null : fault.equals("invalid-time") ? "24:00" : "01:02";
        assertStatus(400, () -> service.recordHandover(alice, INSTANCE, made.cardId(),
            new CardModels.ChangeHandover(made.version(), Card.HandoverStatus.HANDED_OVER, date, time)).block());
        assertThat(service.get(alice, INSTANCE, made.cardId()).block()).isEqualTo(made);
    }

    @ParameterizedTest
    @EnumSource(value = Card.HandoverStatus.class, names = {"NOT_HANDED_OVER", "UNKNOWN"})
    void nonActualStatesCannotCarryAnInventedHandoverTime(Card.HandoverStatus status) {
        var card = create();
        assertStatus(400, () -> service.recordHandover(alice, INSTANCE, card.cardId(),
            new CardModels.ChangeHandover(card.version(), status, "2026-10-27", "01:02")).block());
        assertThat(service.get(alice, INSTANCE, card.cardId()).block()).isEqualTo(card);
    }

    @Test
    void unchangedNotHandedStatementIsAnIdempotentReadAndKeepsItsOriginalFactOwner() {
        var card = create();
        var replay = service.recordHandover(bob, INSTANCE, card.cardId(),
            change(card.version() + 1, Card.HandoverStatus.NOT_HANDED_OVER)).block();
        assertThat(replay).isEqualTo(card);
        assertThat(replay.handover().actor()).isEqualTo("alice");
        assertThat(events.values()).extracting(AuditEvent::action).doesNotContain("RECORD_HANDOVER");
    }

    @ParameterizedTest
    @EnumSource(value = Card.HandoverStatus.class, names = {"HANDED_OVER", "UNKNOWN"})
    void handedOrUnknownCardsFreezeContentReturnsReleaseAndDirectReturnBoundary(Card.HandoverStatus status) {
        var made = make(create());
        var frozen = service.recordHandover(alice, INSTANCE, made.cardId(), status == Card.HandoverStatus.HANDED_OVER
            ? hand(made.version()) : change(made.version(), status)).block();
        assertFrozen(frozen);
        assertStatus(409, () -> service.voidCard(alice, INSTANCE, frozen.cardId(), new CardModels.VoidCard(frozen.version(), "损坏")).block());
        var note = service.editNote(alice, INSTANCE, frozen.cardId(),
            new CardModels.EditNote(frozen.version(), "保留事实并补充说明")).block();
        var reread = service.get(alice, INSTANCE, frozen.cardId()).block();
        assertThat(note.text()).isEqualTo("保留事实并补充说明");
        assertThat(reread.handover()).isEqualTo(frozen.handover());
        assertThat(reread.eyeball()).isEqualTo(frozen.eyeball());
        var allowed = service.actions(alice, INSTANCE, frozen.cardId()).block().allowed();
        assertThat(allowed).contains("EDIT_NOTE").doesNotContain("EDIT", "RETURN_TO_PRODUCTION", "RETURN_TO_CREATION", "RELEASE", "PACK");
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "date", "time"})
    void actualHandoverCannotBeRevokedOrItsActualTimeRewritten(String field) {
        var made = make(create());
        var handed = service.recordHandover(alice, INSTANCE, made.cardId(), hand(made.version())).block();
        var changed = new CardModels.ChangeHandover(handed.version(), field.equals("status")
            ? Card.HandoverStatus.NOT_HANDED_OVER : Card.HandoverStatus.HANDED_OVER,
            field.equals("status") ? null : field.equals("date") ? "2026-10-28" : "2026-10-27",
            field.equals("status") ? null : field.equals("time") ? "01:02:04" : "01:02:03");
        assertStatus(409, () -> service.recordHandover(alice, INSTANCE, handed.cardId(), changed).block());
        assertThat(service.get(alice, INSTANCE, handed.cardId()).block()).isEqualTo(handed);
    }

    @Test
    void originalHandoverReplayByAnotherAuthorizedOperatorRecoversOriginalAuditWithoutReplacingActorOrTime() {
        var made = make(create());
        var command = hand(made.version());
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.recordHandover(alice, INSTANCE, made.cardId(), command).block());
        var pending = copy(cards.get(made.cardId()), Card.class);
        assertThat(pending.getHandover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertStatus(409, () -> service.recordHandover(bob, INSTANCE, made.cardId(),
            change(pending.getMetadata().getVersion(), Card.HandoverStatus.NOT_HANDED_OVER)).block());
        successfulAudit();
        var recovered = service.recordHandover(bob, INSTANCE, made.cardId(), command).block();
        assertThat(recovered.handover()).isEqualTo(pending.getHandover());
        assertThat(recovered.updatedBy()).isEqualTo("alice");
        assertThat(recovered.updatedAt()).isEqualTo(pending.getSpec().updatedAt());
        assertThat(events.get(pending.getPendingAudit().id())).isEqualTo(pending.getPendingAudit());
        assertThat(service.recordHandover(bob, INSTANCE, made.cardId(), command).block()).isEqualTo(recovered);
    }

    @Test
    void summaryKeepsSoftDeletedOccupancyAndSeparatesReleasedHistory() {
        var deleted = create();
        service.softDelete(alice, INSTANCE, deleted.cardId(), new CardModels.ChangeCard(deleted.version())).block();
        var released = create();
        service.release(alice, INSTANCE, released.cardId(), new CardModels.ChangeCard(released.version())).block();
        var unknown = create();
        service.recordHandover(alice, INSTANCE, unknown.cardId(), change(unknown.version(), Card.HandoverStatus.UNKNOWN)).block();
        assertThat(service.eyeballSummary(alice, INSTANCE, EXCHANGE).block())
            .isEqualTo(new CardModels.EyeballCardSummary(EXCHANGE, 2, 1, 0, 1, 1, 0));
        var options = summaryOptions(false, Card.HandoverStatus.NOT_HANDED_OVER);
        verify(client).countBy(Card.class, options);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "negative", "failure", "sum", "released-failure"})
    void summaryNeverInventsZeroAfterMissingFailedOrInconsistentCounts(String fault) {
        create();
        var target = fault.equals("released-failure") ? summaryOptions(true, null)
            : summaryOptions(false, Card.HandoverStatus.UNKNOWN);
        switch (fault) {
            case "missing" -> when(client.countBy(Card.class, target)).thenReturn(Mono.empty());
            case "negative" -> when(client.countBy(Card.class, target)).thenReturn(Mono.just(-1L));
            case "failure", "released-failure" -> when(client.countBy(Card.class, target))
                .thenReturn(Mono.error(new IllegalStateException("index failed")));
            case "sum" -> when(client.countBy(Card.class, target)).thenReturn(Mono.just(1L));
            default -> throw new AssertionError(fault);
        }
        assertStatus(503, () -> service.eyeballSummary(alice, INSTANCE, EXCHANGE).block());
    }

    @Test
    void handoverAndSummaryRespectCurrentP03AndSourceOrCardInstance() {
        var card = make(create());
        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, () -> service.recordHandover(alice, INSTANCE, card.cardId(), hand(card.version())).block());
        var originalSpec = cards.get(card.cardId()).getSpec();
        cards.get(card.cardId()).setSpec(new Card.Spec("instance-b", originalSpec.cardDesignId(),
            originalSpec.designName(), originalSpec.qsoSnapshots(), originalSpec.stage(), false, false, null, null,
            "alice", AT, "alice", AT));
        assertStatus(404, () -> service.recordHandover(bob, INSTANCE, card.cardId(), hand(card.version())).block());
        var source = exchanges.get(EXCHANGE);
        var spec = source.getSpec();
        source.setSpec(new EyeballExchange.Spec("instance-b", null, fields, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        assertStatus(404, () -> service.eyeballSummary(bob, INSTANCE, EXCHANGE).block());
        when(callsigns.requireAccessible(alice, INSTANCE)).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, () -> service.eyeballSummary(alice, INSTANCE, EXCHANGE).block());
    }

    @ParameterizedTest
    @EnumSource(value = Card.HandoverStatus.class, names = {"HANDED_OVER", "UNKNOWN"})
    void packingRejectsCompletedOrUnverifiedHandover(Card.HandoverStatus status) {
        var made = make(create());
        var card = service.recordHandover(alice, INSTANCE, made.cardId(), status == Card.HandoverStatus.HANDED_OVER
            ? hand(made.version()) : change(made.version(), status)).block();
        assertStatus(409, () -> new CardPacking(client).requirePackable(INSTANCE, card.cardId(), card.version(), "BG4ABC").block());
        assertThat(service.actions(alice, INSTANCE, card.cardId()).block().allowed()).doesNotContain("PACK");
        verify(client, never()).create(any(Parcel.class));
    }

    @Test
    void offlineDeliveryFiltersDistinguishUnpackedUnknownAndHandedCardsBeforePagination() {
        var waiting = create();
        var made = make(create());
        var handed = service.recordHandover(alice, INSTANCE, made.cardId(), hand(made.version())).block();
        var unknownCard = create();
        var unknown = service.recordHandover(alice, INSTANCE, unknownCard.cardId(), change(unknownCard.version(), Card.HandoverStatus.UNKNOWN)).block();
        var states = Map.of(CardQuery.Delivery.UNPACKED, waiting.cardId(),
            CardQuery.Delivery.OFFLINE_UNKNOWN, unknown.cardId(), CardQuery.Delivery.HANDED_OVER, handed.cardId());
        states.forEach((state, id) -> {
            var query = CardQuery.of(null, null, null, state.name(), 1, 1, "EYEBALL_OFFLINE", EXCHANGE);
            var result = service.list(alice, INSTANCE, query).block();
            assertThat(result.total()).isEqualTo(1);
            assertThat(result.items()).extracting(CardModels.CardListItem::cardId).containsExactly(id);
            assertThat(result.items().getFirst().delivery()).isEqualTo(state);
        });
    }

    private void assertFrozen(CardModels.CardView card) {
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), fields, "不应写入")).block());
        assertStatus(409, () -> service.voidCard(alice, INSTANCE, card.cardId(), new CardModels.VoidCard(card.version(), "损坏")).block());
        assertStatus(409, () -> service.release(alice, INSTANCE, card.cardId(), new CardModels.ChangeCard(card.version())).block());
    }

    private long count(ListOptions query) {
        for (boolean released : List.of(false, true)) {
            for (Boolean voided : java.util.Arrays.asList(null, false, true)) {
                for (Card.HandoverStatus state : java.util.Arrays.asList(null, Card.HandoverStatus.NOT_HANDED_OVER, Card.HandoverStatus.HANDED_OVER, Card.HandoverStatus.UNKNOWN)) {
                    if (query.equals(summaryOptions(released, state, voided))) {
                        return cards.values().stream().filter(card -> card.getSpec().callsignId().equals(INSTANCE)
                            && card.type() == Card.Type.EYEBALL_OFFLINE && card.getEyeball().exchangeId().equals(EXCHANGE)
                            && card.getSpec().released() == released && (voided == null || card.voided() == voided)
                            && (state == null || card.getHandover().status() == state)).count();
                    }
                }
            }
        }
        throw new AssertionError("unexpected count query: " + query);
    }

    private static ListOptions summaryOptions(boolean released, Card.HandoverStatus status) {
        return summaryOptions(released, status, status == null ? null : false);
    }

    private static ListOptions summaryOptions(boolean released, Card.HandoverStatus status, Boolean voided) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", INSTANCE))
            .andQuery(equal("exchangeId", EXCHANGE)).andQuery(equal("type", Card.Type.EYEBALL_OFFLINE.name()))
            .andQuery(equal("spec.released", Boolean.toString(released)));
        if (voided != null) { options.andQuery(equal("voided", voided.toString())); }
        if (status != null) { options.andQuery(equal("handoverStatus", status.name())); }
        return options.build();
    }

    @Test
    void voidedPhysicalCardRemainsConsumedButIsNotWaitingForHandover() {
        var made = make(create());
        service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(made.version(), "印错")).block();
        var summary = service.eyeballSummary(alice, INSTANCE, EXCHANGE).block();
        assertThat(summary.unreleased()).isEqualTo(1);
        assertThat(summary.voided()).isEqualTo(1);
        assertThat(summary.notHandedOver()).isZero();
        assertThat(summary.released()).isZero();
    }

    private CardModels.CardView create() { return service.createEyeball(alice, INSTANCE, request()).block(); }
    private CardModels.CardView make(CardModels.CardView card) {
        return service.complete(alice, INSTANCE, card.cardId(),
            new CardModels.CompleteCard(card.version(), Card.ProductionMethod.HANDWRITTEN)).block();
    }
    private static CardModels.ChangeHandover hand(Long version) {
        return new CardModels.ChangeHandover(version, Card.HandoverStatus.HANDED_OVER, "2026-10-27", "01:02:03");
    }
    private static CardModels.ChangeHandover change(Long version, Card.HandoverStatus status) {
        return new CardModels.ChangeHandover(version, status, null, null);
    }
    private static CardModels.CreateEyeball request() {
        return new CardModels.CreateEyeball(UUID.randomUUID().toString(), DESIGN, EXCHANGE, 7L, 11L);
    }
    private Card persist(Card value, long version) {
        value.getMetadata().setVersion(version);
        cards.put(value.getMetadata().getName(), copy(value, Card.class));
        return value;
    }
    private void successfulAudit() {
        when(audit.append(any())).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            var previous = events.putIfAbsent(event.id(), event);
            assertThat(previous == null || previous.equals(event)).isTrue();
        }));
    }
    private static <T> T copy(T value, Class<T> type) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type);
    }
    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
