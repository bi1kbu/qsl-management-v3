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

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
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
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class EyeballCardServiceTest {
    private static final String INSTANCE = "instance-a";
    private static final String EXCHANGE = "exchange-a";
    private static final String DESIGN = "design-a";
    private static final Instant AT = Instant.parse("2026-10-26T01:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final StockService stock = mock(StockService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final QsoOperations qsoOperations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = mock(CardImageService.class);
    private final CardService service = new CardService(client, callsigns, stock, operations,
        audit, images, qsoOperations, com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, Card> cards = new HashMap<>();
    private final Map<String, EyeballExchange> exchanges = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final EyeballFields initial = new EyeballFields("BI1KBU/P", "BG4ABC/P",
        "2026-10-26", "00:34", "上海", "原始留言");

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
        // QSO indexes intentionally remain unavailable: eye cards must not depend on them.
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(INSTANCE));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "activity-a", true,
            false, "alice", AT, "alice", AT, null, 0));
        when(callsigns.requireAccessible(alice, INSTANCE)).thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireManagement(alice, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(alice, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(images.view(null)).thenReturn(Mono.empty());
        var exchange = new EyeballExchange();
        exchange.setMetadata(RequestIdentity.metadata(EXCHANGE));
        exchange.getMetadata().setVersion(7L);
        exchange.setSpec(new EyeballExchange.Spec(INSTANCE, "邮件人工登记", initial, "alice", AT, "alice", AT));
        exchanges.put(EXCHANGE, exchange);
        when(client.fetch(eq(EyeballExchange.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(exchanges.get(call.getArgument(1)), EyeballExchange.class)));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(cards.get(call.getArgument(1)), Card.class)));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata("design-a"));
        design.getMetadata().setVersion(11L);
        design.setSpec(new CardDesign.Spec(INSTANCE, "眼球卡款", new CardDesign.Usages(false, true, true),
            null, true, false, 1L, 180L, "alice", AT, "alice", AT));
        when(stock.forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_ONLINE))
            .thenReturn(Mono.just(new StockService.CardStock(design)));
        when(client.create(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), 1L)));
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Card card = call.getArgument(0);
            return persist(card, card.getMetadata().getVersion() + 1);
        }));
        successfulAudit();
    }

    @Test
    void createAndContentReadsUseIndependentEyeballSnapshotWithoutQsoOrSourceWrites() {
        var created = service.createEyeball(alice, INSTANCE, request()).block();
        assertThat(created.type()).isEqualTo(Card.Type.EYEBALL_ONLINE);
        assertThat(created.stage()).isEqualTo(Card.Stage.CREATION);
        assertThat(created.eyeball().fields()).isEqualTo(initial);
        assertThat(created.currentExchangeId()).isEqualTo(EXCHANGE);
        assertThat(created.currentQsoIds()).isEmpty();
        assertThat(created.qsoSnapshots()).isEmpty();
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(created);
        var changedSource = new EyeballFields("BI1KBU", "BG5XYZ", "2026-10-27", "01:02:03", null, "来源更正");
        changeSource(changedSource);
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().eyeball().fields()).isEqualTo(initial);
        var wrongRecipient = new EyeballFields("BI1KBU/M", "BG6XYZ/P", "2026-10-28", "02:03", "北京", "卡面更正");
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, created.cardId(),
            new CardModels.EditEyeball(created.version(), wrongRecipient)).block());
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().eyeball().fields()).isEqualTo(initial);
        var changedCard = new EyeballFields("BI1KBU/M", initial.call(), "2026-10-28", "02:03", "北京", "卡面更正");
        var edited = service.editEyeball(alice, INSTANCE, created.cardId(),
            new CardModels.EditEyeball(created.version(), changedCard)).block();
        assertThat(edited.eyeball().fields()).isEqualTo(changedCard);
        assertThat(exchanges.get(EXCHANGE).getSpec().fields()).isEqualTo(changedSource);
        assertThat(edited.eyeball().exchangeId()).isEqualTo(EXCHANGE);
        assertThat(events.values()).anySatisfy(event -> {
            assertThat(event.action()).isEqualTo("MANUAL_UPDATE");
            assertThat(event.changes()).contains(new AuditEvent.Change("eyeball.stationCallsign", "BI1KBU/P", "BI1KBU/M"));
        });
        verify(client, never()).fetch(eq(Qso.class), anyString());
        verify(client, never()).create(any(Qso.class));
        verify(client, never()).update(any(Qso.class));
        verify(client, never()).update(any(EyeballExchange.class));
    }

    @Test
    void publishedOnlineSnapshotKeepsEditingProductionAndBothDeliveryOptions() {
        var created = service.createEyeball(alice, INSTANCE, request()).block();
        var storedJson = JsonUtils.jsonToObject(JsonUtils.objectToJson(cards.get(created.cardId())), Map.class);
        var eye = (Map<?, ?>) storedJson.get("eyeball");
        eye.remove("kind");
        eye.remove("occasion");
        storedJson.remove("handover");
        cards.put(created.cardId(), JsonUtils.jsonToObject(JsonUtils.objectToJson(storedJson), Card.class));
        var historical = service.get(alice, INSTANCE, created.cardId()).block();
        assertThat(historical.type()).isEqualTo(Card.Type.EYEBALL_ONLINE);
        assertThat(historical.eyeball().fields()).isEqualTo(initial);
        assertThat(historical.handover()).isNull();
        var fields = new EyeballFields(initial.stationCallsign(), initial.call(), initial.exchangeDate(),
            initial.exchangeTime(), initial.location(), "旧线上卡更正");
        var edited = service.editEyeball(alice, INSTANCE, historical.cardId(),
            new CardModels.EditEyeball(historical.version(), fields)).block();
        var made = service.complete(alice, INSTANCE, edited.cardId(),
            new CardModels.CompleteCard(edited.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        new com.bi1kbu.qsl.parcel.CardPacking(client).requirePackable(INSTANCE, made.cardId(), made.version(), "BG4ABC").block();
        assertThat(made.eyeball().fields()).isEqualTo(fields);
        assertThat(exchanges.get(EXCHANGE).getSpec().fields()).isEqualTo(initial);
        var handed = service.recordHandover(alice, INSTANCE, made.cardId(),
            new CardModels.ChangeHandover(made.version(), Card.HandoverStatus.HANDED_OVER,
                "2026-10-27", "01:02")).block();
        assertThat(handed.handover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertStatus(400, () -> service.eyeballSummary(alice, INSTANCE, EXCHANGE).block());
    }

    @Test
    void onlineCardCannotAcquireAnOfflineOccasionThroughContentEditing() {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        assertStatus(400, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), initial, "线下场合")).block());
        assertThat(service.get(alice, INSTANCE, card.cardId()).block()).isEqualTo(card);
    }

    @Test
    void oneSourceCanCreateSeparatePhysicalCardsAndEachCommandCreatesOnlyOne() {
        var command = request();
        var first = service.createEyeball(alice, INSTANCE, command).block();
        var second = service.createEyeball(alice, INSTANCE, request()).block();
        assertThat(first.cardId()).isNotEqualTo(second.cardId());
        assertThat(first.currentExchangeId()).isEqualTo(second.currentExchangeId());
        assertThat(service.createEyeball(alice, INSTANCE, command).block()).isEqualTo(first);
        assertThat(cards).hasSize(2);
        verify(stock, org.mockito.Mockito.times(2)).forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_ONLINE);
    }

    @Test
    void originalCreateRetryAfterEditingSourceAndCardReturnsTheSameCardWithoutRevalidatingPreviews() {
        var command = request();
        var first = service.createEyeball(alice, INSTANCE, command).block();
        var editedFields = new EyeballFields("BI1KBU", initial.call(), "2026-10-27", "12:34", null, "后来更正");
        var edited = service.editEyeball(alice, INSTANCE, first.cardId(),
            new CardModels.EditEyeball(first.version(), editedFields)).block();
        exchanges.clear();
        when(stock.forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_ONLINE))
            .thenReturn(Mono.error(new IllegalStateException("预览已失效")));
        assertThat(service.createEyeball(alice, INSTANCE, command).block()).isEqualTo(edited);
        assertThat(cards).hasSize(1);
        verify(client, org.mockito.Mockito.times(1)).fetch(EyeballExchange.class, EXCHANGE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "version", "pending", "missing"})
    void sourceBoundaryRejectsUnavailableRecordsBeforeStockOrCardWrite(String reason) {
        var exchange = exchanges.get(EXCHANGE);
        if (reason.equals("scope")) {
            exchange.setSpec(new EyeballExchange.Spec("instance-b", "来源", initial, "bob", AT, "bob", AT));
        } else if (reason.equals("version")) {
            exchange.getMetadata().setVersion(8L);
        } else if (reason.equals("pending")) {
            exchange.setPendingAudit(new AuditEvent("pending", AT, "alice", INSTANCE,
                "EyeballExchange", EXCHANGE, "UPDATE", List.of()));
        } else {
            exchanges.clear();
        }
        assertStatus(reason.equals("scope") || reason.equals("missing") ? 404 : 409,
            () -> service.createEyeball(alice, INSTANCE, request()).block());
        assertThat(cards).isEmpty();
        verify(stock, never()).forNewCard(anyString(), anyString(), any(), any());
        verify(client, never()).create(any(Card.class));
    }

    @Test
    void sourceReadFailureCannotBecomeAnEmptyOrSuccessfulCard() {
        when(client.fetch(EyeballExchange.class, EXCHANGE))
            .thenReturn(Mono.error(new IllegalStateException("source unavailable")));
        assertThatThrownBy(() -> service.createEyeball(alice, INSTANCE, request()).block())
            .hasMessageContaining("source unavailable");
        assertThat(cards).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"exchange", "design"})
    void createRequiresBothPreviewVersions(String field) {
        var command = new CardModels.CreateEyeball(UUID.randomUUID().toString(), DESIGN, EXCHANGE,
            field.equals("exchange") ? null : 7L, field.equals("design") ? null : 11L);
        assertStatus(400, () -> service.createEyeball(alice, INSTANCE, command).block());
        assertThat(cards).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "purpose", "stock"})
    void stockChecksReceiveTheEyeballUsageAndTheirFailuresRemainVisible(String reason) {
        var failure = new CardCreationConflict(reason.equals("version")
            ? CardCreationConflict.Reason.STOCK_CHANGED : CardCreationConflict.Reason.STOCK_UNAVAILABLE,
            "库存检查拒绝：" + reason);
        when(stock.forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_ONLINE)).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> service.createEyeball(alice, INSTANCE, request()).block()).isSameAs(failure);
        verify(stock).forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_ONLINE);
        assertThat(cards).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"design", "exchange"})
    void reusedRequestCannotChangeItsPhysicalCardIdentity(String changed) {
        var command = request();
        service.createEyeball(alice, INSTANCE, command).block();
        assertStatus(409, () -> service.createEyeball(alice, INSTANCE, new CardModels.CreateEyeball(
            command.requestId(), changed.equals("design") ? "design-b" : DESIGN,
            changed.equals("exchange") ? "exchange-b" : EXCHANGE, 7L, 11L)).block());
        assertThat(cards).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource("incompleteOrInvalidContent")
    void editingNeverAllowsClearingRequiredEyeFacts(EyeballFields fields) {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        assertStatus(400, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), fields)).block());
        assertThat(service.get(alice, INSTANCE, card.cardId()).block()).isEqualTo(card);
    }

    private static Stream<Arguments> incompleteOrInvalidContent() {
        return Stream.of(
            Arguments.of((Object) null),
            Arguments.of(new EyeballFields(null, "BG4ABC", "2026-10-26", "01:02", null, null)),
            Arguments.of(new EyeballFields("BI1KBU", " ", "2026-10-26", "01:02", null, null)),
            Arguments.of(new EyeballFields("BI1KBU", "BG4ABC", null, "01:02", null, null)),
            Arguments.of(new EyeballFields("BI1KBU", "BG4ABC", "2026-10-26", null, null, null)),
            Arguments.of(new EyeballFields("BI1KBU", "BG4ABC", "2026-02-30", "01:02", null, null)),
            Arguments.of(new EyeballFields("BI1KBU", "BG4ABC", "2026-10-26", "24:00", null, null)));
    }

    @Test
    void cardEditChecksVersionAndAllowsClearingOnlyOptionalContent() {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version() + 1, initial)).block());
        var optionalEmpty = new EyeballFields(initial.stationCallsign(), initial.call(),
            initial.exchangeDate(), initial.exchangeTime(), null, null);
        var edited = service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), optionalEmpty)).block();
        assertThat(edited.eyeball().fields()).isEqualTo(optionalEmpty);
        assertThat(exchanges.get(EXCHANGE).getSpec().fields()).isEqualTo(initial);
    }

    @Test
    void voidedEyeballKeepsConsumptionSnapshotAndSourceHistoryButEndsCurrentExchange() {
        var created = service.createEyeball(alice, INSTANCE, request()).block();
        var made = service.complete(alice, INSTANCE, created.cardId(), new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, made.cardId(), new CardModels.EditEyeball(made.version(), initial)).block());
        assertStatus(409, () -> service.release(alice, INSTANCE, made.cardId(), new CardModels.ChangeCard(made.version())).block());
        var voided = service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(made.version(), "卡面错误")).block();
        assertThat(voided.released()).isFalse();
        assertThat(voided.currentExchangeId()).isNull();
        assertThat(voided.eyeball()).isEqualTo(created.eyeball());
        assertThat(voided.production()).isEqualTo(made.production());
        assertThat(events.values()).anySatisfy(event -> {
            assertThat(event.action()).isEqualTo("VOID");
            assertThat(event.changes()).contains(new AuditEvent.Change("currentExchangeId", EXCHANGE, null));
        });
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, voided.cardId(), new CardModels.EditEyeball(voided.version(), initial)).block());
    }

    @Test
    void packedCardCannotEditCompleteReleaseOrBypassItsParcelReturn() {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata("parcel-a"));
        parcel.setSpec(new Parcel.Spec(new Parcel.Contact("对方", null, "地址", null, null, null, null), "digest",
            List.of(new Parcel.ConfirmationGroup("group-a", INSTANCE, "BI1KBU", "BG4ABC",
                List.of(card.cardId()), "token", null)), null, "alice", AT, "alice", AT));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(parcel));
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), initial)).block());
        assertStatus(409, () -> service.complete(alice, INSTANCE, card.cardId(),
            new CardModels.CompleteCard(card.version(), Card.ProductionMethod.HANDWRITTEN)).block());
        assertStatus(409, () -> service.release(alice, INSTANCE, card.cardId(),
            new CardModels.ChangeCard(card.version())).block());
        assertThat(service.get(alice, INSTANCE, card.cardId()).block()).isEqualTo(card);
    }

    @Test
    void creationAuditFailureReplaysSameStoredCardAndOriginalActorTime() {
        var command = request();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.createEyeball(alice, INSTANCE, command).block());
        var pending = copy(cards.values().iterator().next(), Card.class);
        assertThat(pending.getPendingAudit()).isNotNull();
        exchanges.clear();
        successfulAudit();
        var recovered = service.createEyeball(alice, INSTANCE, command).block();
        assertThat(cards).hasSize(1);
        assertThat(recovered.createdAt()).isEqualTo(pending.getSpec().createdAt());
        assertThat(recovered.createdBy()).isEqualTo(pending.getSpec().createdBy());
        assertThat(recovered.eyeball()).isEqualTo(pending.getEyeball());
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pending.getPendingAudit().id())).isEqualTo(pending.getPendingAudit());
        verify(stock).forNewCard(INSTANCE, DESIGN, 11L, Card.Type.EYEBALL_ONLINE);
    }

    @Test
    void editAuditFailureKeepsSavedContentAndRequiresRecoveryBeforeAnotherEdit() {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        var fields = new EyeballFields("BI1KBU", initial.call(), "2026-10-27", "01:02:03", null, null);
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(card.version(), fields)).block());
        var pending = copy(cards.get(card.cardId()), Card.class);
        assertThat(pending.getEyeball().fields()).isEqualTo(fields);
        assertStatus(409, () -> service.editEyeball(alice, INSTANCE, card.cardId(),
            new CardModels.EditEyeball(pending.getMetadata().getVersion(), initial)).block());
        successfulAudit();
        service.retryAudit(alice, INSTANCE, card.cardId()).block();
        var recovered = service.get(alice, INSTANCE, card.cardId()).block();
        assertThat(recovered.eyeball().fields()).isEqualTo(fields);
        assertThat(recovered.updatedAt()).isEqualTo(pending.getSpec().updatedAt());
        assertThat(events.get(pending.getPendingAudit().id())).isEqualTo(pending.getPendingAudit());
    }

    @Test
    void releaseAuditFailureKeepsHistoryAndClearsOnlyTheCurrentExchangeRelation() {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        var release = new CardModels.ChangeCard(card.version());
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.release(alice, INSTANCE, card.cardId(), release).block());
        var pending = copy(cards.get(card.cardId()), Card.class);
        assertThat(pending.getSpec().released()).isTrue();
        assertThat(pending.currentExchangeId()).isNull();
        assertThat(pending.getEyeball()).isEqualTo(card.eyeball());
        successfulAudit();
        var recovered = service.release(alice, INSTANCE, card.cardId(), release).block();
        assertThat(recovered.release()).isEqualTo(pending.getSpec().release());
        assertThat(recovered.eyeball()).isEqualTo(card.eyeball());
        assertThat(recovered.currentExchangeId()).isNull();
        assertThat(events.get(pending.getPendingAudit().id())).isEqualTo(pending.getPendingAudit());
        var another = service.createEyeball(alice, INSTANCE, request()).block();
        assertThat(another.currentExchangeId()).isEqualTo(EXCHANGE);
        assertThat(cards).hasSize(2);
    }

    @Test
    void uncertainCreateOutcomePausesAndOriginalRequestRecoversPersistedCardAfterIndexReinitialization() {
        var command = request();
        when(client.create(any(Card.class))).thenAnswer(call -> Mono.defer(() -> {
            persist(call.getArgument(0), 1L);
            return Mono.error(new IllegalStateException("commit acknowledgement lost"));
        }));
        assertStatus(503, () -> service.createEyeball(alice, INSTANCE, command).block());
        assertThat(cards).hasSize(1);
        var saved = copy(cards.values().iterator().next(), Card.class);
        assertStatus(503, () -> service.createEyeball(alice, INSTANCE, command).block());
        operations.indexesReady();
        var recovered = service.createEyeball(alice, INSTANCE, command).block();
        assertThat(recovered.cardId()).isEqualTo(saved.getMetadata().getName());
        assertThat(recovered.createdAt()).isEqualTo(saved.getSpec().createdAt());
        assertThat(recovered.eyeball()).isEqualTo(saved.getEyeball());
        assertThat(cards).hasSize(1);
        verify(client).create(any(Card.class));
    }

    @Test
    void importantContentReadAuditFailureDoesNotReturnTheSnapshotButStatusRemainsReadable() {
        var card = service.createEyeball(alice, INSTANCE, request()).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.get(alice, INSTANCE, card.cardId()).block());
        assertThat(service.status(alice, INSTANCE, card.cardId()).block().type()).isEqualTo(Card.Type.EYEBALL_ONLINE);
    }

    @Test
    void permissionFailurePrecedesSourceAndCardReads() {
        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN)));
        assertStatus(403, () -> service.createEyeball(alice, INSTANCE, request()).block());
        verify(client, never()).fetch(eq(EyeballExchange.class), anyString());
        verify(client, never()).fetch(eq(Card.class), anyString());
    }

    private void changeSource(EyeballFields fields) {
        var source = exchanges.get(EXCHANGE);
        var old = source.getSpec();
        source.setSpec(new EyeballExchange.Spec(old.callsignId(), old.source(), fields,
            old.createdBy(), old.createdAt(), "bob", AT.plusSeconds(60)));
        source.getMetadata().setVersion(source.getMetadata().getVersion() + 1);
    }

    private CardModels.CreateEyeball request() {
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
