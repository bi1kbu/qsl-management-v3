package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.qso.QsoDetails;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class CardServiceTest {
    private static final String INSTANCE = "instance-a";
    private static final String DESIGN = "design-a";
    private static final String QSO = "qso-a";
    private static final Instant CREATED_AT = Instant.parse("2026-10-18T01:00:00Z");

    private final com.bi1kbu.qsl.qso.QsoOperations qsoOperations = new com.bi1kbu.qsl.qso.QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardImageService images = new CardImageService(client);
    private final StockService stock = org.mockito.Mockito.spy(
        new StockService(client, callsigns, operations, audit, images,
            mock(com.bi1kbu.qsl.application.ApplicationReservations.class)));
    private final List<com.bi1kbu.qsl.papermail.PaperMailEvent> mailEvents = new java.util.ArrayList<>();
    private boolean mailRecordingFails;
    private final CardService service = new CardService(client, callsigns, stock, operations, audit, images, qsoOperations, com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations(),
        (mailActor, mailEvent) -> Mono.fromRunnable(() -> {
            if (mailRecordingFails) { throw new IllegalStateException("mail storage unavailable"); }
            mailEvents.add(mailEvent);
        }));
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, Card> cards = new HashMap<>();
    private final Map<String, Qso> qsos = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private CardDesign design;

    @BeforeEach
    void storage() {
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty());
        when(callsigns.requireAccessible(any(Actor.class), any(String.class))).thenReturn(
            Mono.error(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "无权访问此呼号实例")));
        when(callsigns.requireOperation(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireAuditRecovery(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(callsigns.requireManagement(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(
            Mono.just(new com.bi1kbu.qsl.api.ApiModels.InstancePermissions(
                true, true, true, true, true, true, true, true, true, true, true, true, true)));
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
        qsoOperations.indexesReady();
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty());
        successfulAudit();
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(INSTANCE));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "activity-a", true,
            false, "alice", CREATED_AT, "alice", CREATED_AT, null, 0));
        when(callsigns.requireAccessible(alice, INSTANCE)).thenReturn(Mono.just(instance));

        design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata(DESIGN));
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 1L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        org.mockito.Mockito.doAnswer(invocation -> Mono.fromSupplier(() -> copy(design, CardDesign.class)))
            .when(stock).requireDesign(INSTANCE, DESIGN);
        org.mockito.Mockito.doAnswer(invocation -> Mono.fromSupplier(() -> inventory(180)))
            .when(stock).inventory(any(CardDesign.class));
        qsos.put(QSO, qso(INSTANCE, QSO, "BG4ABC/P"));

        when(client.fetch(eq(Card.class), anyString())).thenAnswer(invocation -> Mono.defer(() -> {
            Card card = cards.get(invocation.getArgument(1));
            return card == null ? Mono.empty() : Mono.just(copy(card, Card.class));
        }));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(invocation -> Mono.defer(() -> {
            Qso qso = qsos.get(invocation.getArgument(1));
            return qso == null ? Mono.empty() : Mono.just(copy(qso, Qso.class));
        }));
        // This fixture has one selectable QSO. Real Halo index behavior has separate probes.
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> cards.values().stream()
                .filter(card -> card.currentQsoIds().contains(QSO)).count()));
        when(client.create(any(Card.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), 1L)));
        successfulUpdates();
    }

    @Test
    void productionMailStartsOnlyAfterCompletionAndReplayRetainsTheConfirmedEmail() {
        var created = service.create(alice, INSTANCE, request()).block();
        assertThat(mailEvents).isEmpty();
        var command = new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN, "recipient@example.test");
        var completed = service.complete(alice, INSTANCE, created.cardId(), command).block();
        var event = cards.get(created.cardId()).getPaperMailEvent();
        assertThat(event).isNotNull();
        assertThat(event.occurredAt()).isEqualTo(completed.production().at());
        assertThat(event.email()).isEqualTo("recipient@example.test");
        assertThat(mailEvents).containsExactly(event);
        service.complete(alice, INSTANCE, created.cardId(), command).block();
        assertThat(mailEvents).containsExactly(event, event);
        assertStatus(409, () -> service.complete(alice, INSTANCE, created.cardId(),
            new CardModels.CompleteCard(completed.version(), Card.ProductionMethod.HANDWRITTEN, "other@example.test")).block());
    }

    @Test
    void mailRecordingFailureLeavesCompletedBusinessAndItsDurableEventForRecovery() {
        var created = service.create(alice, INSTANCE, request()).block();
        var command = new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN, "recipient@example.test");
        mailRecordingFails = true;
        assertThatThrownBy(() -> service.complete(alice, INSTANCE, created.cardId(), command).block())
            .isInstanceOf(IllegalStateException.class);
        var saved = cards.get(created.cardId());
        assertThat(saved.getSpec().stage()).isEqualTo(Card.Stage.MADE);
        assertThat(saved.getPaperMailEvent()).isNotNull();
        mailRecordingFails = false;
        service.complete(alice, INSTANCE, created.cardId(), command).block();
        assertThat(mailEvents).containsExactly(saved.getPaperMailEvent());
    }

    @Test
    void invalidNotificationMailboxDoesNotCompleteCardAndMissingMailboxCreatesNoEvent() {
        var created = service.create(alice, INSTANCE, request()).block();
        assertStatus(400, () -> service.complete(alice, INSTANCE, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN, "one@example.test,two@example.test")).block());
        assertThat(cards.get(created.cardId()).getSpec().stage()).isEqualTo(Card.Stage.CREATION);
        service.complete(alice, INSTANCE, created.cardId(), new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        assertThat(cards.get(created.cardId()).getPaperMailEvent()).isNull();
        assertThat(mailEvents).isEmpty();
    }

    @Test
    void originalCreationResumesAnAlreadyWrittenAutomaticAssociationAfterAuditFailure() {
        String receivedId = "received-a";
        var item = new ReceivedItem();
        item.setMetadata(RequestIdentity.metadata(receivedId));
        item.getMetadata().setVersion(3L);
        item.setSpec(new ReceivedItem.Spec(INSTANCE, 1L,
            new ReceivedFields(ReceivedItem.Kind.QSL, "BG4ABC/P", "2026-10-18", null, null),
            "alice", CREATED_AT, "alice", CREATED_AT));
        var reversed = ListOptions.builder().andQuery(equal("spec.callsignId", INSTANCE))
            .andQuery(equal("softDeleted", "false")).andQuery(equal("spec.fields.kind", "QSL"))
            .andQuery(equal("callSubject", "BG4ABC")).build();
        when(client.listAll(eq(ReceivedItem.class), eq(reversed), any(Sort.class))).thenReturn(Flux.just(item));
        var current = ListOptions.builder().andQuery(equal("spec.callsignId", INSTANCE))
            .andQuery(equal("currentReceivedIds", receivedId)).build();
        when(client.listAll(eq(Card.class), eq(current), any(Sort.class))).thenAnswer(call ->
            Flux.fromIterable(cards.values()).filter(card -> card.currentReceivedIds().contains(receivedId))
                .map(card -> copy(card, Card.class)));
        var eligible = ListOptions.builder().andQuery(equal("spec.callsignId", INSTANCE))
            .andQuery(equal("voided", "false")).andQuery(equal("spec.released", "false"))
            .andQuery(equal("spec.deleted", "false")).andQuery(equal("auditPending", "false"))
            .andQuery(equal("snapshotCallSubjects", "BG4ABC")).build();
        when(client.listAll(eq(Card.class), eq(eligible), any(Sort.class))).thenAnswer(call ->
            Flux.fromIterable(cards.values()).filter(card -> card.getPendingAudit() == null)
                .map(card -> copy(card, Card.class)));
        var failure = new AtomicBoolean(true);
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> {
            AuditEvent event = call.getArgument(0);
            if (ReceivedCardMatching.AUDIT_ACTION.equals(event.action()) && failure.getAndSet(false)) {
                return Mono.error(new IllegalStateException("automatic association audit unavailable"));
            }
            return Mono.fromRunnable(() -> events.putIfAbsent(event.id(), event));
        });

        var command = request();
        assertStatus(503, () -> service.create(alice, INSTANCE, command).block());
        var stored = cards.values().iterator().next();
        assertThat(stored.currentReceivedIds()).containsExactly(receivedId);
        assertThat(stored.getPendingAudit().action()).isEqualTo(ReceivedCardMatching.AUDIT_ACTION);
        assertThat(stored.isReceivedMatchPending()).isTrue();

        var recovered = service.create(alice, INSTANCE, command).block();
        assertThat(recovered.cardId()).isEqualTo(stored.getMetadata().getName());
        assertThat(cards).hasSize(1);
        var complete = cards.get(recovered.cardId());
        assertThat(complete.getReceivedLinks()).isEqualTo(stored.getReceivedLinks());
        assertThat(complete.getPendingAudit()).isNull();
        assertThat(complete.isReceivedMatchPending()).isFalse();
        assertThat(events.values()).filteredOn(event -> ReceivedCardMatching.AUDIT_ACTION.equals(event.action())).hasSize(1);
    }

    @Test
    void plannedCardSurvivesHaloVersionResetWithOriginalBusinessRevisions() {
        var command = plannedRequest();
        qsos.get(QSO).getMetadata().setVersion(0L);
        design.getMetadata().setVersion(0L);

        var result = service.createPlanned(alice, INSTANCE, command).block();

        assertThat(cards).hasSize(1);
        assertThat(result.currentQsoIds()).containsExactly(QSO);
        assertThat(cards.get(result.cardId()).getSpec().qsoSnapshots()).singleElement()
            .satisfies(snapshot -> assertThat(snapshot.fields()).isEqualTo(qsos.get(QSO).getSpec().fields()));
    }

    @Test
    void plannedCardRejectsChangedQsoEvenWhenHaloVersionsCoincide() {
        var command = plannedRequest();
        qsos.get(QSO).getMetadata().setVersion(0L);
        qsos.get(QSO).setBusinessRevision(UUID.randomUUID().toString());

        assertThatThrownBy(() -> service.createPlanned(alice, INSTANCE, command).block())
            .isInstanceOfSatisfying(CardCreationConflict.class,
                error -> assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.QSO_CHANGED));
        assertThat(cards).isEmpty();
    }

    @Test
    void plannedCardWithMissingFrozenRevisionDoesNotTreatMissingCurrentRevisionAsEqual() {
        var command = new CardModels.PlannedCard(UUID.randomUUID().toString(), DESIGN, List.of(QSO),
            new HashMap<>(), null);
        assertThatThrownBy(() -> service.createPlanned(alice, INSTANCE, command).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("请重新预览");
        assertThat(cards).isEmpty();
    }

    @Test
    void savedPlannedCardReplaysBeforeStaleSourcesAndStockAfterNativeRestore() {
        var command = plannedRequest();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertThatThrownBy(() -> service.createPlanned(alice, INSTANCE, command).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
        assertThat(cards).hasSize(1);
        var existing = cards.values().iterator().next();
        var originalAudit = existing.getPendingAudit();
        var originalSnapshots = existing.getSpec().qsoSnapshots();
        existing.getMetadata().setVersion(0L);
        qsos.get(QSO).setBusinessRevision(UUID.randomUUID().toString());
        qsos.get(QSO).setDeleted(true);
        design.setBusinessRevision(UUID.randomUUID().toString());
        successfulAudit();

        var recovered = service.createPlanned(alice, INSTANCE, command).block();

        assertThat(recovered.cardId()).isEqualTo(existing.getMetadata().getName());
        assertThat(cards).hasSize(1);
        assertThat(cards.get(recovered.cardId()).getSpec().qsoSnapshots()).isEqualTo(originalSnapshots);
        assertThat(events).containsEntry(originalAudit.id(), originalAudit);
    }

    @Test
    void repeatedNoteEditsAfterHaloVersionResetKeepDistinctAuditEvents() {
        var created = service.create(alice, INSTANCE, request()).block();
        cards.get(created.cardId()).getMetadata().setVersion(0L);
        service.editNote(alice, INSTANCE, created.cardId(), new CardModels.EditNote(0L, "first note")).block();
        cards.get(created.cardId()).getMetadata().setVersion(0L);

        service.editNote(alice, INSTANCE, created.cardId(), new CardModels.EditNote(0L, "second note")).block();

        assertThat(events.values().stream().filter(event -> "MANUAL_NOTE".equals(event.action())).toList())
            .hasSize(2).extracting(AuditEvent::id).doesNotHaveDuplicates();
    }

    private CardModels.PlannedCard plannedRequest() {
        qsos.get(QSO).setBusinessRevision(UUID.randomUUID().toString());
        design.setBusinessRevision(UUID.randomUUID().toString());
        return new CardModels.PlannedCard(UUID.randomUUID().toString(), DESIGN, List.of(QSO),
            Map.of(QSO, qsos.get(QSO).getBusinessRevision()), design.getBusinessRevision());
    }

    @Test
    void softDeletedQsoCannotCreateNewCardButOriginalCreateReplayRemainsReadable() {
        var input = request();
        var created = service.create(alice, INSTANCE, input).block();
        qsos.get(QSO).setDeleted(true);
        assertThat(service.create(alice, INSTANCE, input).block()).isEqualTo(created);
        assertThatThrownBy(() -> service.create(alice, INSTANCE, request()).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("已删除");
        assertThat(cards).hasSize(1);
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(created);
    }

    @ParameterizedTest
    @ValueSource(strings = {"manual", "planned"})
    void suppressedQsoRejectsNewCardWithoutConsumingStockOrChangingSource(String entry) {
        var planned = plannedRequest();
        qsos.get(QSO).setCardSuppressed(true);
        var before = JsonUtils.objectToJson(qsos.get(QSO));

        assertThatThrownBy(() -> {
            if (entry.equals("planned")) { service.createPlanned(alice, INSTANCE, planned).block(); }
            else { service.create(alice, INSTANCE, request()).block(); }
        }).isInstanceOfSatisfying(CardCreationConflict.class, error -> {
            assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.QSO_UNAVAILABLE);
            assertThat(error.getReason()).contains("暂不发纸质卡");
        });

        assertThat(cards).isEmpty();
        assertThat(events).isEmpty();
        assertThat(JsonUtils.objectToJson(qsos.get(QSO))).isEqualTo(before);
        verify(client, never()).create(any(Card.class));
        verify(client, never()).update(any(Qso.class));
        verify(client, never()).update(any(CardDesign.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"manual", "planned"})
    void savedCardReplaysAfterQsoSuppressionWithoutCreatingAnotherCard(String entry) {
        var manual = request();
        var planned = plannedRequest();
        var original = entry.equals("planned")
            ? service.createPlanned(alice, INSTANCE, planned).block()
            : service.create(alice, INSTANCE, manual).block();
        qsos.get(QSO).setCardSuppressed(true);
        var stored = JsonUtils.objectToJson(cards);
        var creationEvents = events.values().stream().filter(event -> event.action().equals("CREATE")).toList();

        var replay = entry.equals("planned")
            ? service.createPlanned(alice, INSTANCE, planned).block()
            : service.create(alice, INSTANCE, manual).block();

        assertThat(replay).isEqualTo(original);
        assertThat(cards).hasSize(1);
        assertThat(JsonUtils.objectToJson(cards)).isEqualTo(stored);
        assertThat(events.values().stream().filter(event -> event.action().equals("CREATE")).toList())
            .isEqualTo(creationEvents);
        verify(client, org.mockito.Mockito.times(1)).create(any(Card.class));
    }

    @Test
    void newQslCardRejectsDisabledDeletedAndEyeballOnlyStock() {
        var originalDesign = design.getSpec();
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(false, true, true),
            null, true, false, 1L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, false, false, 1L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, true, 1L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        design.setSpec(originalDesign);
        assertThat(service.create(alice, INSTANCE, request()).block()).isNotNull();
        assertThat(cards).hasSize(1);
    }

    @Test
    void createCopiesKnownFieldsAndUnknownsWithoutWritingBackToQso() {
        var created = service.create(alice, INSTANCE, request()).block();

        assertThat(created.callsignId()).isEqualTo(INSTANCE);
        assertThat(created.stage()).isEqualTo(Card.Stage.CREATION);
        assertThat(created.released()).isFalse();
        assertThat(created.deleted()).isFalse();
        assertThat(created.currentQsoIds()).containsExactly(QSO);
        assertThat(created.designName()).isEqualTo("测试卡款");
        assertThat(created.qsoSnapshots()).singleElement().satisfies(snapshot -> {
            assertThat(snapshot.stationCallsign()).isEqualTo("BI1KBU/P");
            assertThat(snapshot.call()).isEqualTo("BG4ABC/P");
            assertThat(snapshot.timeOn()).isEqualTo("12:34");
            assertThat(snapshot.freq()).isEqualTo("14.074");
            assertThat(snapshot.address()).isEqualTo("上海邮寄地址");
            assertThat(snapshot.qth()).isNull();
            assertThat(snapshot.gridsquare()).isNull();
        });
        verify(client, never()).update(any(Qso.class));
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(created);
    }

    @Test
    void multiQsoCardChecksAllPreviewsAndPreservesBothSnapshotsOnReleaseAndRetry() {
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 2L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        design.getMetadata().setVersion(7L);
        qsos.put("qso-b", qso(INSTANCE, "qso-b", "bg4abc/p "));
        qsos.get(QSO).getMetadata().setVersion(5L);
        qsos.get("qso-b").getMetadata().setVersion(5L);
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        var request = new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN,
            List.of(QSO, "qso-b"), Map.of(QSO, 5L, "qso-b", 5L), 7L);

        var created = service.create(alice, INSTANCE, request).block();

        assertThat(created.qsoSnapshots()).extracting(CardModels.QsoSnapshotView::qsoId)
            .containsExactly(QSO, "qso-b");
        assertThat(created.qsoSnapshots().get(1).call()).isEqualTo("bg4abc/p ");
        assertThat(created.currentQsoIds()).containsExactlyInAnyOrder(QSO, "qso-b");
        qsos.get(QSO).getMetadata().setVersion(6L);
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 1L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        design.getMetadata().setVersion(8L);
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(created);
        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        assertThat(released.currentQsoIds()).isEmpty();
        assertThat(released.qsoSnapshots()).isEqualTo(created.qsoSnapshots());
    }

    @ParameterizedTest
    @ValueSource(strings = {"deleted", "version", "occupied", "suppressed"})
    void unavailableSecondQsoRejectsTheWholeCardWithoutSavingTheFirstSnapshot(String failure) {
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 2L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        qsos.put("qso-b", qso(INSTANCE, "qso-b", "BG4ABC/P"));
        qsos.get(QSO).getMetadata().setVersion(5L);
        qsos.get("qso-b").getMetadata().setVersion(5L);
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        var expectedReason = CardCreationConflict.Reason.QSO_UNAVAILABLE;
        if (failure.equals("deleted")) {
            qsos.get("qso-b").setDeleted(true);
        } else if (failure.equals("suppressed")) {
            qsos.get("qso-b").setCardSuppressed(true);
        } else if (failure.equals("version")) {
            qsos.get("qso-b").getMetadata().setVersion(6L);
            expectedReason = CardCreationConflict.Reason.QSO_CHANGED;
        } else {
            when(client.countBy(eq(Card.class), any(ListOptions.class)))
                .thenReturn(Mono.just(0L), Mono.just(1L));
        }
        var command = new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN,
            List.of(QSO, "qso-b"), Map.of(QSO, 5L, "qso-b", 5L), null);
        var reason = expectedReason;

        assertThatThrownBy(() -> service.create(alice, INSTANCE, command).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(reason));

        assertThat(cards).isEmpty();
        assertThat(events).isEmpty();
        verify(client, never()).create(any(Card.class));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void multiQsoReleaseAuditFailureClearsAllRelationsAndRecoveryKeepsOneReleaseReceipt() {
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 2L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        qsos.put("qso-b", qso(INSTANCE, "qso-b", "BG4ABC/P"));
        var command = new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN,
            List.of(QSO, "qso-b"));
        var created = service.create(alice, INSTANCE, command).block();
        var releaseCommand = new CardModels.ChangeCard(created.version());
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(
            new IllegalStateException("audit storage unavailable")));

        assertStatus(503, () -> service.release(alice, INSTANCE, created.cardId(), releaseCommand).block());
        var pending = cards.get(created.cardId());
        var pendingEvent = pending.getPendingAudit();
        var release = pending.getSpec().release();
        assertThat(pending.getSpec().released()).isTrue();
        assertThat(pending.currentQsoIds()).isEmpty();
        assertThat(pending.getSpec().qsoSnapshots()).extracting(Card.QsoSnapshot::qsoId)
            .containsExactly(QSO, "qso-b");
        assertThat(pendingEvent.changes()).contains(
            new AuditEvent.Change("currentQsoIds", "qso-a,qso-b", ""));

        successfulAudit();
        var recovered = serviceAfterIndexRebuild();
        var complete = recovered.release(alice, INSTANCE, created.cardId(), releaseCommand).block();
        var retry = recovered.release(alice, INSTANCE, created.cardId(), releaseCommand).block();
        assertThat(retry).isEqualTo(complete);
        assertThat(complete.release()).isEqualTo(release);
        assertThat(complete.qsoSnapshots()).isEqualTo(created.qsoSnapshots());
        assertThat(complete.auditPending()).isFalse();
        assertThat(events.get(pendingEvent.id())).isEqualTo(pendingEvent);
        assertThat(events.values().stream().filter(event -> event.action().equals("RELEASE"))).hasSize(1);
        var replacement = recovered.create(alice, INSTANCE, new CardModels.CreateCard(
            UUID.randomUUID().toString(), DESIGN, List.of(QSO, "qso-b"))).block();
        assertThat(replacement.currentQsoIds()).containsExactlyInAnyOrder(QSO, "qso-b");
        assertThat(cards.values().stream().filter(card -> !card.getSpec().released())).hasSize(1);
        assertThat(recovered.create(alice, INSTANCE, command).block()).isEqualTo(complete);
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void multiQsoCardRejectsOverCapacityAndMismatchedFullCallsignWithoutSaving() {
        qsos.put("qso-b", qso(INSTANCE, "qso-b", "BG4ABC/P"));
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        var request = new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN,
            List.of(QSO, "qso-b"));
        assertThatThrownBy(() -> service.create(alice, INSTANCE, request).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.STOCK_UNAVAILABLE));
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 2L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        qsos.put("qso-b", qso(INSTANCE, "qso-b", "BG4ABC/MM"));
        assertThatThrownBy(() -> service.create(alice, INSTANCE, request).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.QSO_UNAVAILABLE));
        assertThat(cards).isEmpty();
    }

    @Test
    void cardCreationVersionMismatchHasStableReasonBeforeAnyWrite() {
        var request = new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN,
            List.of(QSO), Map.of(QSO, 3L), null);
        qsos.get(QSO).getMetadata().setVersion(4L);
        assertThatThrownBy(() -> service.create(alice, INSTANCE, request).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.QSO_CHANGED));
        assertThat(cards).isEmpty();
    }

    @Test
    void newCardRequiresBothFullCallsignsEvenForOneHistoricalQso() {
        var source = qsos.get(QSO);
        var original = source.getSpec();
        source.setSpec(new Qso.Spec(original.callsignId(), original.activityId(), historicalFields("BG4ABC"),
            original.createdBy(), original.createdAt(), original.updatedBy(), original.updatedAt()));
        assertThatThrownBy(() -> service.create(alice, INSTANCE, request()).block())
            .isInstanceOfSatisfying(CardCreationConflict.class, error ->
                assertThat(error.reasonCode()).isEqualTo(CardCreationConflict.Reason.QSO_UNAVAILABLE));
        assertThat(cards).isEmpty();
    }

    @Test
    void multiQsoSnapshotEditChangesOnlySelectedSnapshotAndKeepsAssociation() {
        design.setSpec(new CardDesign.Spec(INSTANCE, "测试卡款", new CardDesign.Usages(true, false, false),
            null, true, false, 2L, 180L, "alice", CREATED_AT, "alice", CREATED_AT));
        qsos.put("qso-b", qso(INSTANCE, "qso-b", "BG4ABC/P"));
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        var created = service.create(alice, INSTANCE, new CardModels.CreateCard(
            UUID.randomUUID().toString(), DESIGN, List.of(QSO, "qso-b"))).block();
        var originalQso = copy(qsos.get("qso-b"), Qso.class);

        assertStatus(409, () -> service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), changedFields())).block());
        assertStatus(404, () -> service.editSnapshot(alice, INSTANCE, created.cardId(), "other-qso",
            confirmedEdit(created.version(), changedFields())).block());
        var edited = service.editSnapshot(alice, INSTANCE, created.cardId(), "qso-b",
            confirmedEdit(created.version(), changedFields())).block();

        assertThat(edited.qsoSnapshots().getFirst()).isEqualTo(created.qsoSnapshots().getFirst());
        assertThat(edited.qsoSnapshots().get(1).call()).isEqualTo("BG4ABC/P");
        assertThat(edited.qsoSnapshots().get(1).mode()).isEqualTo("CW");
        assertThat(edited.currentQsoIds()).containsExactlyInAnyOrder(QSO, "qso-b");
        assertThat(qsos.get("qso-b")).usingRecursiveComparison().isEqualTo(originalQso);
        assertThat(edited.qsoSnapshots().get(1).activityId())
            .isEqualTo(created.qsoSnapshots().get(1).activityId());
    }

    @ParameterizedTest
    @CsvSource(value = {"<null>,C4FM", "FT8,C4FM", "C4FM,DSTAR", "C4FM,NOT_A_MODE"}, nullValues = "<null>")
    void cardEditCannotIntroduceOrReplaceAnImportOnlyMode(String previousMode, String requestedMode) {
        var source = qsos.get(QSO);
        var spec = source.getSpec();
        var fields = fieldsWithMode(spec.fields(), previousMode);
        source.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), fields,
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        var created = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        assertStatus(400, () -> service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), fieldsWithMode(fields, requestedMode))).block());
        assertThat(cards.get(created.cardId())).usingRecursiveComparison().isEqualTo(before);
        assertThat(qsos.get(QSO).getSpec().fields()).isEqualTo(fields);
    }

    @Test
    void cardEditPreservesItsOwnLegacyModeIndependentlyOfSourceAndAllowsOfficialModeOrConfirmedClear() {
        var source = qsos.get(QSO);
        var spec = source.getSpec();
        var original = fieldsWithMode(spec.fields(), "C4FM");
        source.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), original,
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        var created = service.create(alice, INSTANCE, request()).block();
        var sourceChanged = fieldsWithMode(spec.fields(), "DSTAR");
        source.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), sourceChanged,
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        var retained = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), fieldsWithMode(changedFields(), "c4fm"))).block();
        assertThat(retained.qsoSnapshots().getFirst().mode()).isEqualTo("C4FM");
        assertThat(retained.qsoSnapshots().getFirst().qsoDate()).isEqualTo("2026-10-19");
        assertStatus(400, () -> service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(retained.version(), fieldsWithMode(changedFields(), "DSTAR"))).block());
        var replaced = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(retained.version(), fieldsWithMode(changedFields(), "CW"))).block();
        assertThat(replaced.qsoSnapshots().getFirst().mode()).isEqualTo("CW");
        var cleared = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(replaced.version(), fieldsWithMode(changedFields(), null))).block();
        assertThat(cleared.qsoSnapshots().getFirst().mode()).isNull();
        assertThat(qsos.get(QSO).getSpec().fields()).isEqualTo(sourceChanged);
        assertThat(cleared.currentQsoIds()).isEqualTo(created.currentQsoIds());
        assertThat(cleared.createdAt()).isEqualTo(created.createdAt());
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void importedCardKeepsUnknownFactsAfterConfirmedEditAndSourceQsoChanges() {
        var source = qsos.get(QSO);
        var sourceSpec = source.getSpec();
        source.setImportOrigin(importOrigin());
        source.setSpec(new Qso.Spec(sourceSpec.callsignId(), sourceSpec.activityId(),
            fieldsWithStation(historicalFields("BG4ABC"), "BI1KBU/P"),
            sourceSpec.createdBy(), sourceSpec.createdAt(), sourceSpec.updatedBy(), sourceSpec.updatedAt()));
        var command = request();
        var created = service.create(alice, INSTANCE, command).block();
        var original = created.qsoSnapshots().getFirst();
        assertThat(original.qsoDate()).isNull();
        assertThat(original.timeOn()).isNull();
        assertThat(original.stationCallsign()).isEqualTo("BI1KBU/P");
        assertThat(original.mode()).isNull();
        assertThat(original.details()).isNull();
        assertThat(original.txPwr()).isNull();
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().qsoSnapshots()).containsExactly(original);

        qsos.put(QSO, qso(INSTANCE, QSO, "BG5XYZ"));
        var changedSource = copy(qsos.get(QSO), Qso.class);
        assertThat(service.create(alice, INSTANCE, command).block().qsoSnapshots()).containsExactly(original);
        var edited = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), fieldsWithStation(historicalFields("BG4ABC"), "BI1KBU/M"))).block();
        var snapshot = edited.qsoSnapshots().getFirst();
        assertThat(snapshot.call()).isEqualTo("BG4ABC");
        assertThat(snapshot.qsoDate()).isNull();
        assertThat(snapshot.timeOn()).isNull();
        assertThat(snapshot.mode()).isNull();
        assertThat(snapshot.freq()).isNull();
        assertThat(snapshot.myCity()).isNull();
        assertThat(snapshot.qth()).isNull();
        assertThat(snapshot.details()).isNull();
        assertThat(snapshot.txPwr()).isNull();
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(edited);
        assertThat(qsos.get(QSO)).usingRecursiveComparison().isEqualTo(changedSource);
        assertThat(edited.currentQsoIds()).isEqualTo(created.currentQsoIds());
        assertThat(edited.createdAt()).isEqualTo(created.createdAt());
        assertThat(lastEvent(created.cardId(), "MANUAL_UPDATE").changes()).containsExactly(
            new AuditEvent.Change("qsoSnapshots[" + QSO + "].stationCallsign", "BI1KBU/P", "BI1KBU/M"));
        verify(client, never()).update(any(Qso.class));
        verify(client, never()).update(any(CardDesign.class));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"BG5XYZ", "BG4ABCD/M", "F/BG4ABC/P"})
    void recipientSubjectCannotBeChangedOrClearedEvenWithIncompleteConfirmation(String call) {
        var created = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        var fields = (com.fasterxml.jackson.databind.node.ObjectNode) JsonUtils.mapper()
            .valueToTree(qsos.get(QSO).getSpec().fields());
        fields.put("call", call);
        var changed = JsonUtils.jsonToObject(fields.toString(), QsoFields.class);
        assertThatThrownBy(() -> service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), changed)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(409);
                assertThat(error.getReason()).contains("释放原卡");
            });
        assertThat(cards.get(created.cardId())).usingRecursiveComparison().isEqualTo(before);
        assertThat(events).hasSize(1);
        verify(client, never()).update(any(Qso.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BG4ABC", "BG4ABC/MM"})
    void recipientSuffixCanBeCorrectedOnAnUnmadeCardWithoutChangingTheSourceLog(String call) {
        var created = service.create(alice, INSTANCE, request()).block();
        var source = copy(qsos.get(QSO), Qso.class);
        var fields = JsonUtils.mapper().<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(source.getSpec().fields());
        fields.put("call", call);

        var updated = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), JsonUtils.jsonToObject(fields.toString(), QsoFields.class))).block();

        assertThat(updated.qsoSnapshots()).singleElement().satisfies(snapshot -> assertThat(snapshot.call()).isEqualTo(call));
        assertThat(updated.currentQsoIds()).containsExactly(QSO);
        assertThat(qsos.get(QSO)).usingRecursiveComparison().isEqualTo(source);
        assertThat(lastEvent(created.cardId(), "MANUAL_UPDATE").changes()).contains(
            new AuditEvent.Change("qsoSnapshots[" + QSO + "].call", "BG4ABC/P", call));
    }

    @Test
    void editingUnchangedComplexRecipientPreservesItsConfirmedSubjectWhenLegacyInputOmitsIt() {
        var qso = qsos.get(QSO);
        var source = qso.getSpec();
        var json = JsonUtils.mapper().<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(source.fields());
        json.put("call", "F/BG4ABC/P");
        json.put("callSubject", "BG4ABC");
        qso.setSpec(new Qso.Spec(source.callsignId(), source.activityId(), JsonUtils.jsonToObject(json.toString(), QsoFields.class),
            source.createdBy(), source.createdAt(), source.updatedBy(), source.updatedAt()));
        var created = service.create(alice, INSTANCE, request()).block();
        json.remove("callSubject");
        json.put("qth", "只更正卡片的通联地点");

        var updated = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), JsonUtils.jsonToObject(json.toString(), QsoFields.class))).block();

        assertThat(updated.qsoSnapshots()).singleElement().satisfies(snapshot -> {
            assertThat(snapshot.call()).isEqualTo("F/BG4ABC/P");
            assertThat(snapshot.callSubject()).isEqualTo("BG4ABC");
            assertThat(snapshot.qth()).isEqualTo("只更正卡片的通联地点");
        });
        assertThat(qsos.get(QSO).getSpec().fields().qth()).isNotEqualTo("只更正卡片的通联地点");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(booleans = false)
    void incompleteCardEditRequiresExplicitConfirmationBeforeWriting(Boolean confirmed) throws Exception {
        var created = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        var mapper = JsonUtils.mapper();
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(
            confirmedEdit(created.version(), historicalFields("BG4ABC/P")));
        if (confirmed == null) { json.remove("confirmIncomplete"); }
        else { json.put("confirmIncomplete", confirmed); }
        var unconfirmed = mapper.treeToValue(json, CardModels.EditCard.class);
        assertThatThrownBy(() -> service.edit(alice, INSTANCE, created.cardId(), unconfirmed).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(400);
                assertThat(error.getReason()).contains("再次确认", "通联日期", "开始时间", "我方实际呼号",
                    "模式", "波段和频率", "我方地点和网格", "对方通联地点");
            });
        assertThat(cards.get(created.cardId())).usingRecursiveComparison().isEqualTo(before);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyCardSourceCanClearRequiredFactsExceptRecipientAfterExplicitConfirmation(boolean imported) {
        if (imported) { qsos.get(QSO).setImportOrigin(importOrigin()); }
        var created = service.create(alice, INSTANCE, request()).block();
        var originalQso = copy(qsos.get(QSO), Qso.class);
        var edited = service.edit(alice, INSTANCE, created.cardId(),
            confirmedEdit(created.version(), historicalFields("BG4ABC/P"))).block();
        var snapshot = edited.qsoSnapshots().getFirst();
        assertThat(snapshot.qsoDate()).isNull();
        assertThat(snapshot.timeOn()).isNull();
        assertThat(snapshot.stationCallsign()).isNull();
        assertThat(snapshot.call()).isEqualTo("BG4ABC/P");
        assertThat(snapshot.mode()).isNull();
        assertThat(snapshot.band()).isNull();
        assertThat(snapshot.freq()).isNull();
        assertThat(snapshot.myCity()).isNull();
        assertThat(snapshot.address()).isNull();
        assertThat(qsos.get(QSO)).usingRecursiveComparison().isEqualTo(originalQso);
        assertThat(edited.stage()).isEqualTo(created.stage());
        assertThat(edited.currentQsoIds()).isEqualTo(created.currentQsoIds());
        assertThat(edited.createdAt()).isEqualTo(created.createdAt());
        verify(client, never()).update(any(Qso.class));
        verify(client, never()).update(any(CardDesign.class));
    }

    @ParameterizedTest
    @CsvSource({"qsoDate,2026-02-30", "timeOn,25:00", "mode,NOT_A_MODE", "myGridsquare,INVALID",
        "freq,-1", "txPwr,-1"})
    void confirmedIncompleteCardStillRejectsIllegalFilledFields(String field, String value) throws Exception {
        qsos.get(QSO).setImportOrigin(importOrigin());
        var created = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        var mapper = JsonUtils.mapper();
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(
            confirmedEdit(created.version(), historicalFields("BG4ABC")));
        json.put(field, value);
        var invalid = mapper.treeToValue(json, CardModels.EditCard.class);
        assertStatus(400, () -> service.edit(alice, INSTANCE, created.cardId(), invalid).block());
        assertThat(cards.get(created.cardId())).usingRecursiveComparison().isEqualTo(before);
        assertThat(events).hasSize(1);
    }

    @Test
    void stationEquipmentAndPowerAreCopiedIntoIndependentEditableCardSnapshots() {
        var qso = qsos.get(QSO);
        qso.setActivityName("活动原名");
        var spec = qso.getSpec();
        var f = spec.fields();
        var equipment = new QsoFields(f.qsoDate(), f.timeOn(), f.stationCallsign(), f.call(),
            f.mode(), f.band(), f.freq(), f.myCity(), f.myGridsquare(), f.qth(), f.address(), f.gridsquare(),
            "BG4ABC", "自制设备甲", "倒V", "馈线甲", new BigDecimal("5.000"),
            "设备乙", "八木", "馈线乙", BigDecimal.ZERO);
        qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), equipment,
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        var original = service.create(alice, INSTANCE, request()).block();
        var snapshot = original.qsoSnapshots().getFirst();
        assertThat(snapshot.call()).isEqualTo("BG4ABC/P");
        assertThat(snapshot.callSubject()).isEqualTo("BG4ABC");
        assertThat(snapshot.myRig()).isEqualTo("自制设备甲");
        assertThat(snapshot.myAntenna()).isEqualTo("倒V");
        assertThat(snapshot.myFeedline()).isEqualTo("馈线甲");
        assertThat(snapshot.txPwr()).isEqualTo("5");
        assertThat(snapshot.rig()).isEqualTo("设备乙");
        assertThat(snapshot.antenna()).isEqualTo("八木");
        assertThat(snapshot.feedline()).isEqualTo("馈线乙");
        assertThat(snapshot.rxPwr()).isEqualTo("0");
        assertThat(snapshot.activityName()).isEqualTo("活动原名");

        qsos.put(QSO, qso(INSTANCE, QSO, "BG5XYZ"));
        assertThat(service.get(alice, INSTANCE, original.cardId()).block().qsoSnapshots()).containsExactly(snapshot);
        var edited = service.edit(alice, INSTANCE, original.cardId(), edit(original.version(), changedFields())).block();
        assertThat(edited.qsoSnapshots().getFirst().myRig()).isNull();
        assertThat(edited.qsoSnapshots().getFirst().activityName()).isEqualTo("活动原名");
        assertThat(qsos.get(QSO).getSpec().fields().call()).isEqualTo("BG5XYZ");
        assertThat(lastEvent(original.cardId(), "MANUAL_UPDATE").changes()).contains(
            new AuditEvent.Change("qsoSnapshots[" + QSO + "].myRig", "自制设备甲", null),
            new AuditEvent.Change("qsoSnapshots[" + QSO + "].txPwr", "5", null));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void completeQsoSnapshotKeepsIndependentDetailsAndCardEditsOutOfSourceQso() {
        var details = new QsoDetails("BI1KBU", "BY1OWNER", LocalDate.of(2026, 10, 18),
            "12:35", "USB", new BigDecimal("14.075000"), "20m", "59", "57", "张三",
            new BigDecimal("31.5"), "普通备注", "第一行\r\n第二行", "73", "BURO",
            "SAT", "U/V", "TESTSAT", "SAMPLE", new BigInteger("123"), new BigInteger("124"),
            "EMA", "MA,TEST", "AS", 24, 318, "AS-123", 44, "BG4", "BJ",
            new BigInteger("12345"), "上海原文", "上海国际地址", "北京旧称", "发射机国际",
            "天线国际", "对方设备国际", "姓名原文", "国际备注", "国际笔记", "国际附言",
            new BigDecimal("12.50"), new BigDecimal("20.25"), new BigDecimal("8.75"),
            new BigDecimal("15.50"));
        var fields = new QsoFields(LocalDate.of(2026, 10, 18), "12:34", "BI1KBU/P", "BG4ABC/P",
            "SSB", "20m", new BigDecimal("14.074000"), "北京", "OM89", "上海", "上海邮寄地址",
            "PM01", "BG4ABC", "自制设备甲", "倒V", "馈线甲", new BigDecimal("5.000"),
            "设备乙", "八木", "馈线乙", BigDecimal.ZERO, details);
        var source = qsos.get(QSO);
        var sourceSpec = source.getSpec();
        source.setSpec(new Qso.Spec(sourceSpec.callsignId(), sourceSpec.activityId(), fields,
            sourceSpec.createdBy(), sourceSpec.createdAt(), sourceSpec.updatedBy(), sourceSpec.updatedAt()));
        source.setActivityName("活动原名");

        var created = service.create(alice, INSTANCE, request()).block();
        var originalSnapshot = created.qsoSnapshots().getFirst();
        assertThat(cards.get(created.cardId()).getSpec().qsoSnapshots().getFirst().fields()).isEqualTo(fields);
        assertThat(originalSnapshot.details()).isEqualTo(QsoDetails.Input.from(details));
        assertThat(originalSnapshot.timeOn()).isEqualTo("12:34");
        assertThat(originalSnapshot.freq()).isEqualTo("14.074");
        assertThat(originalSnapshot.myCity()).isEqualTo("北京");
        assertThat(originalSnapshot.qth()).isEqualTo("上海");
        assertThat(originalSnapshot.callSubject()).isEqualTo("BG4ABC");
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().qsoSnapshots())
            .containsExactly(originalSnapshot);

        qsos.put(QSO, qso(INSTANCE, QSO, "BG5XYZ"));
        var correctedQso = copy(qsos.get(QSO), Qso.class);
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().qsoSnapshots())
            .containsExactly(originalSnapshot);

        var edit = editWithDetails(created.version(), fields, changedCardDetails(details));
        var edited = service.edit(alice, INSTANCE, created.cardId(), edit).block();
        var editedSnapshot = edited.qsoSnapshots().getFirst();
        assertThat(editedSnapshot.details().commentIntl()).isEqualTo("卡片专用国际备注");
        assertThat(editedSnapshot.details().myAntennaLength()).isEqualTo("13.75");
        assertThat(editedSnapshot.qsoId()).isEqualTo(originalSnapshot.qsoId());
        assertThat(editedSnapshot.activityId()).isEqualTo(originalSnapshot.activityId());
        assertThat(edited.callsignId()).isEqualTo(created.callsignId());
        assertThat(edited.cardDesignId()).isEqualTo(created.cardDesignId());
        assertThat(edited.currentQsoIds()).isEqualTo(created.currentQsoIds());
        assertThat(edited.createdAt()).isEqualTo(created.createdAt());
        assertThat(edited.createdBy()).isEqualTo(created.createdBy());
        assertThat(qsos.get(QSO)).usingRecursiveComparison().isEqualTo(correctedQso);
        assertThat(lastEvent(created.cardId(), "MANUAL_UPDATE").changes()).containsExactlyInAnyOrder(
            new AuditEvent.Change("qsoSnapshots[" + QSO + "].commentIntl", "国际备注", "卡片专用国际备注"),
            new AuditEvent.Change("qsoSnapshots[" + QSO + "].myAntennaLength", "12.5", "13.75"));
        verify(client, never()).update(any(Qso.class));
        verify(client, never()).update(any(CardDesign.class));
    }

    @Test
    void retryUsesOriginalCommandAndSnapshotAfterQsoAndDesignChanged() {
        var request = request();
        var original = service.create(alice, INSTANCE, request).block();
        qsos.put(QSO, qso(INSTANCE, QSO, "BG5XYZ"));
        design.setSpec(new CardDesign.Spec(INSTANCE, "新卡款名称", new CardDesign.Usages(true, false, false),
            null, true, false, 1L, 180L, "alice", CREATED_AT, "alice", CREATED_AT.plusSeconds(60)));

        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(original);
        assertThat(service.get(alice, INSTANCE, original.cardId()).block()).isEqualTo(original);
        assertThat(cards).hasSize(1);
        assertStatus(409, () -> service.create(alice, INSTANCE,
            new CardModels.CreateCard(request.requestId(), "another-design", List.of(QSO))).block());
        assertStatus(409, () -> service.create(alice, INSTANCE,
            new CardModels.CreateCard(request.requestId(), DESIGN, List.of("another-qso"))).block());
    }

    @Test
    void cardKeepsOriginalImageWhenDesignChangesAndSourceDisappears() {
        var image = new CardImage("image-a", "/upload/original.png");
        design.setImage(image);
        var print = new CardImage("back", "/upload/back.png");
        design.setBackImage(print);
        var layout = design.designLayoutKey();
        var attachment = CardImageServiceTest.attachment("alice", "image/png", image.path());
        when(client.fetch(run.halo.app.core.extension.attachment.Attachment.class, "image-a"))
            .thenReturn(Mono.just(attachment));
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        assertThat(created.image().path()).isEqualTo(image.path());
        var frozen = cards.get(created.cardId());
        assertThat(frozen.getImage()).isEqualTo(image);
        assertThat(frozen.getPrintImage()).isEqualTo(print);
        assertThat(frozen.getPrintSide()).isEqualTo(CardDesign.Side.BACK);
        assertThat(frozen.getDesignLayoutKey()).isEqualTo(layout);
        assertThat(frozen.imagesForRetention()).containsExactly(image, print);
        assertThat(events.get(created.cardId() + ":create").changes()).contains(
            new AuditEvent.Change("imageAttachmentName", null, "image-a"),
            new AuditEvent.Change("imagePath", null, image.path()));

        design.setImage(new CardImage("image-b", "/upload/new.png"));
        design.setBackImage(null);
        design.setPrintSide(CardDesign.Side.FRONT);
        assertThat(design.designLayoutKey()).isNotEqualTo(layout);
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(created);
        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        assertThat(deleted.image()).isEqualTo(created.image());
        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(deleted.version())).block();
        assertThat(released.image()).isEqualTo(created.image());
        assertThat(cards.get(created.cardId()).getPrintImage()).isEqualTo(print);
        assertThat(cards.get(created.cardId()).getDesignLayoutKey()).isEqualTo(layout);

        when(client.fetch(run.halo.app.core.extension.attachment.Attachment.class, "image-a"))
            .thenReturn(Mono.empty());
        var missing = service.get(alice, INSTANCE, created.cardId()).block();
        assertThat(missing.image().attachmentName()).isEqualTo("image-a");
        assertThat(missing.image().path()).isEqualTo(image.path());
        assertThat(missing.image().url()).isNull();
        assertThat(missing.image().unavailableReason()).isNotBlank();
    }

    @Test
    void softDeletionKeepsCurrentAssociationAndBlocksAnotherCard() {
        var created = service.create(alice, INSTANCE, request()).block();
        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();

        assertThat(deleted.deleted()).isTrue();
        assertThat(deleted.released()).isFalse();
        assertThat(deleted.currentQsoIds()).containsExactly(QSO);
        assertThat(deleted.qsoSnapshots()).isEqualTo(created.qsoSnapshots());
        assertThat(deleted.deletion().actor()).isEqualTo("alice");
        assertThat(service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block()).isEqualTo(deleted);
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        assertThat(cards).hasSize(1);
    }

    @Test
    void releaseClearsOnlyCurrentAssociationAndOldCreateRetryCannotReviveIt() {
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(deleted.version())).block();

        assertThat(released.released()).isTrue();
        assertThat(released.deleted()).isTrue();
        assertThat(released.currentQsoIds()).isEmpty();
        assertThat(released.qsoSnapshots()).isEqualTo(created.qsoSnapshots());
        assertThat(released.deletion()).isEqualTo(deleted.deletion());
        assertThat(released.release().actor()).isEqualTo("alice");
        assertThat(service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(deleted.version())).block()).isEqualTo(released);
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(released);
        var replacement = service.create(alice, INSTANCE, request()).block();
        assertThat(replacement.cardId()).isNotEqualTo(created.cardId());
        assertThat(replacement.currentQsoIds()).containsExactly(QSO);
        assertThat(cards).hasSize(2);
    }

    @Test
    void staleClientVersionCannotReleaseOrOverwriteNewerDeletion() {
        var created = service.create(alice, INSTANCE, request()).block();
        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();

        assertStatus(409, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(deleted);
        assertStatus(400, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(null)).block());
    }

    @Test
    void foreignQsoDesignAndCardCannotEnterCurrentInstance() {
        qsos.put("foreign-qso", qso("instance-b", "foreign-qso", "BG4ABC/P"));
        assertStatus(404, () -> service.create(alice, INSTANCE,
            new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN,
                List.of("foreign-qso"))).block());
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前实例中不存在此卡款")))
            .when(stock).requireDesign(INSTANCE, "foreign-design");
        assertStatus(404, () -> service.create(alice, INSTANCE,
            new CardModels.CreateCard(UUID.randomUUID().toString(), "foreign-design",
                List.of(QSO))).block());
        verify(client, never()).create(any(Card.class));

        var foreign = new Card();
        foreign.setMetadata(RequestIdentity.metadata("foreign-card"));
        foreign.getMetadata().setVersion(1L);
        foreign.setSpec(new Card.Spec("instance-b", DESIGN, "他人卡款",
            List.of(new Card.QsoSnapshot("foreign-qso", "activity-b",
                qsos.get("foreign-qso").getSpec().fields(), null)), Card.Stage.CREATION, false,
            false, null, null, "bob", CREATED_AT, "bob", CREATED_AT));
        cards.put("foreign-card", copy(foreign, Card.class));
        assertStatus(404, () -> service.get(alice, INSTANCE, "foreign-card").block());
        assertStatus(404, () -> service.release(alice, INSTANCE, "foreign-card",
            new CardModels.ChangeCard(1L)).block());
        assertStatus(404, () -> service.softDelete(alice, INSTANCE, "foreign-card",
            new CardModels.ChangeCard(1L)).block());
        assertStatus(404, () -> service.edit(alice, INSTANCE, "foreign-card", edit(1L, changedFields())).block());
        assertStatus(404, () -> service.complete(alice, INSTANCE, "foreign-card",
            new CardModels.CompleteCard(1L, Card.ProductionMethod.HANDWRITTEN)).block());
        verify(client, never()).update(any(Card.class));
    }

    @Test
    void authorizationFailureCannotReadCardOrWrite() {
        when(callsigns.requireAccessible(alice, INSTANCE)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));

        assertStatus(403, () -> service.create(alice, INSTANCE, request()).block());
        assertStatus(403, () -> service.get(alice, INSTANCE, "card-id").block());
        assertStatus(403, () -> service.release(alice, INSTANCE, "card-id",
            new CardModels.ChangeCard(1L)).block());
        assertStatus(403, () -> service.edit(alice, INSTANCE, "card-id", edit(1L, changedFields())).block());
        assertStatus(403, () -> service.complete(alice, INSTANCE, "card-id",
            new CardModels.CompleteCard(1L, Card.ProductionMethod.HANDWRITTEN)).block());
        verify(client, never()).fetch(eq(Card.class), anyString());
        verify(client, never()).create(any(Card.class));
        verify(client, never()).update(any(Card.class));
    }

    @Test
    void zeroOrNegativeAvailableStockRejectsCreate() {
        doReturn(Mono.just(inventory(0))).when(stock).inventory(any(CardDesign.class));
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        doReturn(Mono.just(inventory(-1))).when(stock).inventory(any(CardDesign.class));
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        verify(client, never()).create(any(Card.class));
    }

    @Test
    void missingOrFailedAssociationCountNeverCreatesCard() {
        when(client.countBy(eq(Card.class), any(ListOptions.class)))
            .thenReturn(Mono.empty(), Mono.error(new IllegalStateException("index unavailable")));
        assertStatus(503, () -> service.create(alice, INSTANCE, request()).block());
        assertStatus(503, () -> service.create(alice, INSTANCE, request()).block());
        verify(client, never()).create(any(Card.class));
        assertThat(cards).isEmpty();
    }

    @Test
    void inventoryFailureCannotBecomeZeroOccupancyOrCreateSuccess() {
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "库存统计不可用")))
            .when(stock).inventory(any(CardDesign.class));

        assertStatus(503, () -> service.create(alice, INSTANCE, request()).block());
        verify(client, never()).create(any(Card.class));
        assertThat(cards).isEmpty();
    }

    @Test
    void createWriteFailureBeforePersistencePausesUntilIndexReinitialization() {
        var request = request();
        when(client.create(any(Card.class))).thenReturn(Mono.error(
            new IllegalStateException("storage unavailable")));

        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        assertThat(cards).isEmpty();
        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        assertStatus(503, () -> service.list(alice, INSTANCE, 1, 20).block());

        when(client.create(any(Card.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), 1L)));
        var afterRestart = serviceAfterIndexRebuild();
        var recovered = afterRestart.create(alice, INSTANCE, request).block();
        assertThat(recovered.cardId()).isEqualTo(RequestIdentity.name("card",
            INSTANCE + ":alice", request.requestId()));
        assertThat(cards).hasSize(1);
    }

    @Test
    void lostCreateAcknowledgementRemainsReadableAndRetryAfterRebuildReturnsOriginalCard() {
        var request = request();
        when(client.create(any(Card.class))).thenAnswer(invocation -> Mono.defer(() -> {
            persist(invocation.getArgument(0), 1L);
            return Mono.error(new IllegalStateException("acknowledgement lost"));
        }));

        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        assertThat(cards).hasSize(1);
        String id = RequestIdentity.name("card", INSTANCE + ":alice", request.requestId());
        var persisted = service.get(alice, INSTANCE, id).block();
        assertThat(persisted.auditPending()).isTrue();
        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        assertStatus(503, () -> service.release(alice, INSTANCE, id,
            new CardModels.ChangeCard(persisted.version())).block());
        var recovered = serviceAfterIndexRebuild().create(alice, INSTANCE, request).block();
        assertThat(recovered).usingRecursiveComparison().ignoringFields("version", "auditPending")
            .isEqualTo(persisted);
        assertThat(recovered.auditPending()).isFalse();
        assertThat(cards).hasSize(1);
    }

    @Test
    void releaseWriteFailureBeforePersistenceKeepsSnapshotAndCurrentAssociation() {
        var created = service.create(alice, INSTANCE, request()).block();
        when(client.update(any(Card.class))).thenReturn(Mono.error(
            new IllegalStateException("storage unavailable")));

        assertStatus(503, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(created);
        assertStatus(503, () -> service.create(alice, INSTANCE, request()).block());
    }

    @Test
    void lostReleaseAcknowledgementKeepsOneReleaseAndRebuildRetryOnlyAcknowledgesAudit() {
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        when(client.update(any(Card.class))).thenAnswer(invocation -> Mono.defer(() -> {
            persist(invocation.getArgument(0), created.version() + 1);
            return Mono.error(new IllegalStateException("acknowledgement lost"));
        }));

        assertStatus(503, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        var persisted = service.get(alice, INSTANCE, created.cardId()).block();
        assertThat(persisted.released()).isTrue();
        assertThat(persisted.currentQsoIds()).isEmpty();
        assertThat(persisted.qsoSnapshots()).isEqualTo(created.qsoSnapshots());
        assertStatus(503, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        successfulUpdates();
        var recovered = serviceAfterIndexRebuild();
        var complete = recovered.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        assertThat(complete).usingRecursiveComparison().ignoringFields("version", "auditPending")
            .isEqualTo(persisted);
        assertThat(complete.auditPending()).isFalse();
        assertThat(recovered.create(alice, INSTANCE, request).block()).isEqualTo(complete);
    }

    @Test
    void writesRecordActualChangesAndAcknowledgementPreservesBusinessActorAndTime() {
        var created = service.create(alice, INSTANCE, request()).block();
        var creation = events.get(created.cardId() + ":create");
        assertThat(creation.actor()).isEqualTo("alice");
        assertThat(creation.occurredAt()).isEqualTo(created.createdAt());
        assertThat(creation.callsignId()).isEqualTo(INSTANCE);
        assertThat(creation.resource()).isEqualTo("Card");
        assertThat(creation.objectId()).isEqualTo(created.cardId());
        assertThat(creation.action()).isEqualTo("CREATE");
        assertThat(creation.changes()).contains(new AuditEvent.Change("cardDesignId", null, DESIGN));
        assertThat(created.auditPending()).isFalse();
        assertThat(created.updatedAt()).isEqualTo(created.createdAt());

        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        var deletion = events.get(created.cardId() + ":soft-delete");
        assertThat(deletion.changes()).containsExactly(new AuditEvent.Change("deleted", "false", "true"));
        assertThat(deletion.occurredAt()).isEqualTo(deleted.updatedAt());
        assertThat(deleted.createdAt()).isEqualTo(created.createdAt());
        assertThat(deleted.createdBy()).isEqualTo(created.createdBy());

        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(deleted.version())).block();
        assertThat(events.get(created.cardId() + ":release").changes()).containsExactly(
            new AuditEvent.Change("released", "false", "true"),
            new AuditEvent.Change("currentQsoIds", QSO, ""));
        assertThat(released.updatedAt()).isEqualTo(released.release().at());
        assertThat(events).hasSize(3);
    }

    @Test
    void failedCreateAuditIsDurableAndOriginalRequestCompletesWithoutAnotherBusinessWrite() {
        var request = request();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(
            new IllegalStateException("audit storage unavailable")));

        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        String cardId = RequestIdentity.name("card", INSTANCE + ":alice", request.requestId());
        var pending = service.status(alice, INSTANCE, cardId).block();
        var pendingEvent = cards.get(cardId).getPendingAudit();
        assertThat(pending.auditPending()).isTrue();
        assertThat(pendingEvent.action()).isEqualTo("CREATE");
        assertThat(cards).hasSize(1);
        assertStatus(409, () -> service.release(alice, INSTANCE, cardId,
            new CardModels.ChangeCard(pending.version())).block());
        assertStatus(409, () -> service.softDelete(alice, INSTANCE, cardId,
            new CardModels.ChangeCard(pending.version())).block());

        successfulAudit();
        var recovered = service.create(alice, INSTANCE, request).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.createdAt()).isEqualTo(pending.createdAt());
        assertThat(recovered.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(events.values().stream().filter(event -> event.action().equals("CREATE"))).hasSize(1);
        assertThat(events.values().stream().filter(event -> event.action().equals("READ_CONTENT"))).hasSize(1);
        assertThat(events.get(pendingEvent.id())).isEqualTo(pendingEvent);
        assertThat(cards).hasSize(1);
    }

    @Test
    void pendingDeletionCannotBeOverwrittenAndRetryKeepsOriginalActor() {
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));
        assertStatus(503, () -> service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        var pending = service.status(alice, INSTANCE, created.cardId()).block();
        assertThat(pending.deleted()).isTrue();
        assertThat(pending.released()).isFalse();
        assertStatus(409, () -> service.create(alice, INSTANCE, request).block());
        assertStatus(409, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(pending.version())).block());

        Actor admin = new Actor("site-admin", true, false, true);
        var accessible = callsigns.requireAccessible(alice, INSTANCE);
        when(callsigns.requireAccessible(admin, INSTANCE)).thenReturn(accessible);
        successfulAudit();
        var complete = service.retryAudit(admin, INSTANCE, created.cardId()).block();
        assertThat(complete.auditPending()).isFalse();
        assertThat(complete.updatedBy()).isEqualTo("alice");
        assertThat(complete.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(events.get(created.cardId() + ":soft-delete").actor()).isEqualTo("alice");
    }

    @Test
    void sameReleaseRetryCompletesPendingAuditWithoutRepeatingRelease() {
        var created = service.create(alice, INSTANCE, request()).block();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));
        assertStatus(503, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        var pending = service.status(alice, INSTANCE, created.cardId()).block();
        var originalRelease = cards.get(created.cardId()).getSpec().release();

        successfulAudit();
        var complete = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        assertThat(complete.release()).isEqualTo(originalRelease);
        assertThat(complete.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(complete.auditPending()).isFalse();
        assertThat(events.values().stream().filter(event -> event.action().equals("RELEASE"))).hasSize(1);
    }

    @Test
    void failedAuditAcknowledgementRetainsPendingUntilIndexRebuildAndSafeRetry() {
        when(client.update(any(Card.class))).thenReturn(Mono.error(new IllegalStateException("ack failed")));
        var request = request();
        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        String cardId = RequestIdentity.name("card", INSTANCE + ":alice", request.requestId());
        var pending = service.status(alice, INSTANCE, cardId).block();
        assertThat(pending.auditPending()).isTrue();
        assertThat(events).containsOnlyKeys(cardId + ":create");
        assertStatus(503, () -> service.retryAudit(alice, INSTANCE, cardId).block());

        successfulUpdates();
        var complete = serviceAfterIndexRebuild().retryAudit(alice, INSTANCE, cardId).block();
        assertThat(complete.auditPending()).isFalse();
        assertThat(complete.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(events).containsOnlyKeys(cardId + ":create");
    }

    @Test
    void completeContentReadsAreAuditedWithoutChangingCardAndStatusDoesNotReadContent() {
        var created = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        var summary = service.status(alice, INSTANCE, created.cardId()).block();
        assertThat(summary.qsoCount()).isEqualTo(1);
        assertThat(events).hasSize(1);

        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(created);
        assertThat(service.get(alice, INSTANCE, created.cardId()).block()).isEqualTo(created);
        assertThat(events.values().stream().filter(event -> event.action().equals("READ_CONTENT")))
            .hasSize(2).allSatisfy(event -> {
                assertThat(event.actor()).isEqualTo("alice");
                assertThat(event.callsignId()).isEqualTo(INSTANCE);
                assertThat(event.objectId()).isEqualTo(created.cardId());
                assertThat(event.changes()).isEmpty();
            });
        assertThat(cards.get(created.cardId())).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    void contentReadAuditFailureReturnsNoContentButStatusRemainsReadable() {
        var created = service.create(alice, INSTANCE, request()).block();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));
        assertStatus(503, () -> service.get(alice, INSTANCE, created.cardId()).block());
        var summary = service.status(alice, INSTANCE, created.cardId()).block();
        assertThat(summary.version()).isEqualTo(created.version());
        assertThat(summary.updatedAt()).isEqualTo(created.updatedAt());
        assertThat(summary.auditPending()).isFalse();
    }

    @Test
    void replayedCommandsAuditTheirCompleteContentWithoutRepeatingBusinessChanges() {
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(created);
        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        assertThat(service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(0L)).block()).isEqualTo(released);
        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(released.version())).block();
        assertThat(service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(0L)).block()).isEqualTo(deleted);

        assertThat(events.values().stream().filter(event -> event.action().equals("READ_CONTENT"))).hasSize(3);
        assertThat(events.values().stream().filter(event -> event.action().equals("CREATE"))).hasSize(1);
        assertThat(events.values().stream().filter(event -> event.action().equals("RELEASE"))).hasSize(1);
        assertThat(events.values().stream().filter(event -> event.action().equals("SOFT_DELETE"))).hasSize(1);
        assertThat(service.status(alice, INSTANCE, created.cardId()).block().version()).isEqualTo(deleted.version());
    }

    @Test
    void replayCannotReturnCompleteContentWhenReadAuditFails() {
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        var deleted = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(released.version())).block();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));

        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        assertStatus(503, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(0L)).block());
        assertStatus(503, () -> service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(0L)).block());
        var unchanged = service.status(alice, INSTANCE, created.cardId()).block();
        assertThat(unchanged.version()).isEqualTo(deleted.version());
        assertThat(unchanged.updatedAt()).isEqualTo(deleted.updatedAt());
        assertThat(unchanged.auditPending()).isFalse();
        assertThat(events).hasSize(3);
    }

    @Test
    void historicalCardWithoutPendingDoesNotCreateSyntheticPastAudit() {
        var created = service.create(alice, INSTANCE, request()).block();
        events.clear();
        assertThat(service.retryAudit(alice, INSTANCE, created.cardId()).block().auditPending()).isFalse();
        assertThat(events).isEmpty();
    }

    @Test
    void missingRoleCannotReadAuditStatusRetryOrBusinessContent() {
        Actor downgraded = new Actor("alice", false, false, false);
        assertStatus(403, () -> service.status(downgraded, INSTANCE, "card-id").block());
        assertStatus(403, () -> service.retryAudit(downgraded, INSTANCE, "card-id").block());
        assertStatus(403, () -> service.get(downgraded, INSTANCE, "card-id").block());
        assertStatus(403, () -> service.pending(downgraded, INSTANCE, 1, 20).block());
        verify(client, never()).fetch(eq(Card.class), anyString());
        verify(audit, never()).append(any(AuditEvent.class));
    }

    @Test
    void newCardWaitsForStockCreationAuditsButReplayKeepsOriginalCard() {
        var command = request();
        var original = service.create(alice, INSTANCE, command).block();
        var pending = new AuditEvent("stock:create", CREATED_AT, "alice", INSTANCE,
            "CardDesign", DESIGN, "CREATE", List.of());
        design.setPendingAudit(pending);
        assertThat(service.create(alice, INSTANCE, command).block()).isEqualTo(original);
        service.release(alice, INSTANCE, original.cardId(), new CardModels.ChangeCard(original.version())).block();
        assertThat(cards.get(original.cardId()).currentQsoIds()).isEmpty();
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        design.setPendingAudit(null);
        assertThat(service.create(alice, INSTANCE, request()).block()).isNotNull();
        assertThat(cards).hasSize(2);
    }

    @Test
    void manualCardEditChangesOnlySnapshotFieldsAndRecordsFieldPaths() {
        var image = new CardImage("image-a", "/upload/original.png");
        design.setImage(image);
        when(client.fetch(run.halo.app.core.extension.attachment.Attachment.class, "image-a"))
            .thenReturn(Mono.just(CardImageServiceTest.attachment("alice", "image/png", image.path())));
        var request = request();
        var original = service.create(alice, INSTANCE, request).block();
        var originalQso = copy(qsos.get(QSO), Qso.class);
        var edited = service.edit(alice, INSTANCE, original.cardId(), edit(original.version(), changedFields())).block();
        var snapshot = edited.qsoSnapshots().getFirst();
        assertThat(snapshot.qsoId()).isEqualTo(QSO);
        assertThat(snapshot.activityId()).isEqualTo(original.qsoSnapshots().getFirst().activityId());
        assertThat(snapshot.qsoDate()).isEqualTo("2026-10-19");
        assertThat(snapshot.timeOn()).isEqualTo("00:00:01");
        assertThat(snapshot.stationCallsign()).isEqualTo("BI1KBU");
        assertThat(snapshot.call()).isEqualTo("BG4ABC/P");
        assertThat(snapshot.band()).isNull();
        assertThat(snapshot.myCity()).isNull();
        assertThat(snapshot.address()).isNull();
        assertThat(edited.callsignId()).isEqualTo(original.callsignId());
        assertThat(edited.cardDesignId()).isEqualTo(original.cardDesignId());
        assertThat(edited.designName()).isEqualTo(original.designName());
        assertThat(edited.image()).isEqualTo(original.image());
        assertThat(edited.createdBy()).isEqualTo(original.createdBy());
        assertThat(edited.createdAt()).isEqualTo(original.createdAt());
        assertThat(edited.production()).isNull();
        assertThat(edited.currentQsoIds()).containsExactly(QSO);
        assertThat(qsos.get(QSO)).usingRecursiveComparison().isEqualTo(originalQso);
        var event = lastEvent(original.cardId(), "MANUAL_UPDATE");
        assertThat(event.action()).isEqualTo("MANUAL_UPDATE");
        assertThat(event.actor()).isEqualTo("alice");
        assertThat(event.occurredAt()).isEqualTo(edited.updatedAt());
        assertThat(event.changes()).contains(new AuditEvent.Change("qsoSnapshots[" + QSO + "].address",
            "上海邮寄地址", null));
        assertThat(event.changes()).allSatisfy(change -> assertThat(change.field())
            .startsWith("qsoSnapshots[" + QSO + "]."));
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(edited);
        assertThat(cards).hasSize(1);
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void unchangedCardEditAuditsReadWithoutChangingBusinessFacts() {
        var original = service.create(alice, INSTANCE, request()).block();
        var noChange = edit(original.version(), cards.get(original.cardId()).getSpec().qsoSnapshots().getFirst().fields());
        assertThat(service.edit(alice, INSTANCE, original.cardId(), noChange).block()).isEqualTo(original);
        assertThat(events.values().stream().filter(event -> event.action().equals("MANUAL_UPDATE"))).isEmpty();
        assertThat(events.values().stream().filter(event -> event.action().equals("READ_CONTENT"))).hasSize(1);
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.edit(alice, INSTANCE, original.cardId(), noChange).block());
        assertThat(service.status(alice, INSTANCE, original.cardId()).block().version()).isEqualTo(original.version());
    }

    @Test
    void invalidCardEditsAndCompletionDoNotChangeFacts() {
        var original = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(original.cardId()), Card.class);
        for (Long version : new Long[] {null, -1L}) {
            assertStatus(400, () -> service.edit(alice, INSTANCE, original.cardId(), edit(version, changedFields())).block());
            assertStatus(400, () -> service.complete(alice, INSTANCE, original.cardId(),
                new CardModels.CompleteCard(version, Card.ProductionMethod.HANDWRITTEN)).block());
        }
        assertStatus(409, () -> service.edit(alice, INSTANCE, original.cardId(), edit(0L, changedFields())).block());
        assertStatus(409, () -> service.complete(alice, INSTANCE, original.cardId(),
            new CardModels.CompleteCard(0L, Card.ProductionMethod.HANDWRITTEN)).block());
        assertStatus(400, () -> service.complete(alice, INSTANCE, original.cardId(),
            new CardModels.CompleteCard(original.version(), null)).block());
        var incomplete = new QsoFields(LocalDate.of(2026, 10, 19), "00:00", "BI1KBU", "BG4ABC/P", "CW",
            "20m", null, null, null, "南京", null, null,
            null, null, null, null, null, null, null, null, null);
        assertStatus(400, () -> service.edit(alice, INSTANCE, original.cardId(), edit(original.version(), incomplete)).block());
        assertThat(cards.get(original.cardId())).usingRecursiveComparison().isEqualTo(before);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Card.ProductionMethod.class)
    void completionIsExplicitAndReplayKeepsOriginalMethodActorTimeAndContent(Card.ProductionMethod method) {
        var create = request();
        var original = service.create(alice, INSTANCE, create).block();
        assertThat(service.get(alice, INSTANCE, original.cardId()).block().stage()).isEqualTo(Card.Stage.CREATION);
        assertThat(service.get(alice, INSTANCE, original.cardId()).block().production()).isNull();
        var command = new CardModels.CompleteCard(original.version(), method);
        var completed = service.complete(alice, INSTANCE, original.cardId(), command).block();
        assertThat(completed.stage()).isEqualTo(Card.Stage.MADE);
        assertThat(completed.production()).isEqualTo(new Card.Production(method, "alice", completed.updatedAt()));
        assertThat(completed.qsoSnapshots()).isEqualTo(original.qsoSnapshots());
        assertThat(completed.currentQsoIds()).isEqualTo(original.currentQsoIds());
        assertThat(completed.createdAt()).isEqualTo(original.createdAt());
        assertThat(completed.createdBy()).isEqualTo(original.createdBy());
        assertThat(service.status(alice, INSTANCE, original.cardId()).block().production()).isEqualTo(completed.production());
        var admin = new Actor("site-admin", true, false, true);
        var accessible = callsigns.requireAccessible(alice, INSTANCE);
        when(callsigns.requireAccessible(admin, INSTANCE)).thenReturn(accessible);
        assertThat(service.complete(admin, INSTANCE, original.cardId(), command).block()).isEqualTo(completed);
        assertThat(service.create(alice, INSTANCE, create).block()).isEqualTo(completed);
        var other = method == Card.ProductionMethod.HANDWRITTEN
            ? Card.ProductionMethod.EXTERNAL_PRINT : Card.ProductionMethod.HANDWRITTEN;
        assertStatus(409, () -> service.complete(alice, INSTANCE, original.cardId(),
            new CardModels.CompleteCard(completed.version(), other)).block());
        assertStatus(409, () -> service.edit(alice, INSTANCE, original.cardId(), edit(completed.version(), changedFields())).block());
        assertStatus(409, () -> service.release(alice, INSTANCE, original.cardId(),
            new CardModels.ChangeCard(completed.version())).block());
        assertThat(events.values().stream().filter(event -> event.action().equals("COMPLETE"))).hasSize(1);
        assertThat(lastEvent(original.cardId(), "COMPLETE").changes()).containsExactly(
            new AuditEvent.Change("stage", "CREATION", "MADE"),
            new AuditEvent.Change("production.method", null, method.name()),
            new AuditEvent.Change("production.actor", null, "alice"),
            new AuditEvent.Change("production.at", null, completed.production().at().toString()));
        assertThat(cards).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletedOrReleasedCardsCannotEditOrComplete(boolean release) {
        var original = service.create(alice, INSTANCE, request()).block();
        var change = new CardModels.ChangeCard(original.version());
        var inactive = release ? service.release(alice, INSTANCE, original.cardId(), change).block()
            : service.softDelete(alice, INSTANCE, original.cardId(), change).block();
        assertStatus(409, () -> service.edit(alice, INSTANCE, inactive.cardId(), edit(inactive.version(), changedFields())).block());
        assertStatus(409, () -> service.complete(alice, INSTANCE, inactive.cardId(),
            new CardModels.CompleteCard(inactive.version(), Card.ProductionMethod.HANDWRITTEN)).block());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pendingEditOrCompletionMustBeAcknowledgedWithOriginalFacts(boolean complete) {
        var create = request();
        var original = service.create(alice, INSTANCE, create).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> changeCard(service, original, complete));
        var pending = service.status(alice, INSTANCE, original.cardId()).block();
        var pendingEvent = cards.get(original.cardId()).getPendingAudit();
        assertThat(pending.auditPending()).isTrue();
        assertThat(pendingEvent.action()).isEqualTo(complete ? "COMPLETE" : "MANUAL_UPDATE");
        assertStatus(409, () -> service.create(alice, INSTANCE, create).block());
        assertStatus(409, () -> service.edit(alice, INSTANCE, original.cardId(), edit(pending.version(), changedFields())).block());
        if (!complete) {
            assertStatus(409, () -> service.complete(alice, INSTANCE, original.cardId(),
                new CardModels.CompleteCard(pending.version(), Card.ProductionMethod.HANDWRITTEN)).block());
        }
        var admin = new Actor("site-admin", true, false, true);
        var accessible = callsigns.requireAccessible(alice, INSTANCE);
        when(callsigns.requireAccessible(admin, INSTANCE)).thenReturn(accessible);
        successfulAudit();
        var recovered = service.retryAudit(admin, INSTANCE, original.cardId()).block();
        assertThat(recovered.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(recovered.updatedBy()).isEqualTo("alice");
        assertThat(recovered.production()).isEqualTo(pending.production());
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(pendingEvent.id())).isEqualTo(pendingEvent);
        assertThat(service.create(alice, INSTANCE, create).block().production()).isEqualTo(pending.production());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completionRetryCompletesOnlyItsPendingAuditAndReadFailureNeverRepeatsCompletion(boolean failRead) {
        var original = service.create(alice, INSTANCE, request()).block();
        var command = new CardModels.CompleteCard(original.version(), Card.ProductionMethod.HANDWRITTEN);
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.complete(alice, INSTANCE, original.cardId(), command).block());
        var pending = copy(cards.get(original.cardId()), Card.class);
        successfulAudit();
        if (failRead) {
            when(audit.append(any())).thenAnswer(invocation -> {
                AuditEvent event = invocation.getArgument(0);
                return event.action().equals("READ_CONTENT") ? Mono.error(new IllegalStateException("read audit offline"))
                    : Mono.fromRunnable(() -> events.putIfAbsent(event.id(), event));
            });
            assertStatus(503, () -> service.complete(alice, INSTANCE, original.cardId(), command).block());
        } else {
            assertThat(service.complete(alice, INSTANCE, original.cardId(), command).block().production())
                .isEqualTo(pending.getProduction());
        }
        assertThat(cards.get(original.cardId()).getProduction()).isEqualTo(pending.getProduction());
        assertThat(cards.get(original.cardId()).getSpec().updatedAt()).isEqualTo(pending.getSpec().updatedAt());
        assertThat(cards.get(original.cardId()).getPendingAudit()).isNull();
        assertThat(events.values().stream().filter(event -> event.action().equals("COMPLETE"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainEditOrCompletionWriteRequiresRecoveryWithoutInventingSuccess(boolean complete) {
        var original = service.create(alice, INSTANCE, request()).block();
        when(client.update(any(Card.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Card changed = invocation.getArgument(0);
            persist(changed, changed.getMetadata().getVersion() + 1);
            throw new IllegalStateException("lost business write acknowledgement");
        }));
        assertStatus(503, () -> changeCard(service, original, complete));
        var pending = service.status(alice, INSTANCE, original.cardId()).block();
        assertThat(pending.auditPending()).isTrue();
        assertStatus(503, () -> service.retryAudit(alice, INSTANCE, original.cardId()).block());
        successfulUpdates();
        var recovered = serviceAfterIndexRebuild().retryAudit(alice, INSTANCE, original.cardId()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.updatedAt()).isEqualTo(pending.updatedAt());
        assertThat(recovered.production()).isEqualTo(pending.production());
    }

    @Test
    void oldCardHasExplicitNullProductionInContentAndSummary() {
        var original = service.create(alice, INSTANCE, request()).block();
        var mapper = JsonUtils.mapper();
        assertThat(mapper.valueToTree(original).get("production").isNull()).isTrue();
        var summary = service.status(alice, INSTANCE, original.cardId()).block();
        assertThat(mapper.valueToTree(summary).get("production").isNull()).isTrue();
        assertThat(cards.get(original.cardId()).getProduction()).isNull();
    }

    private CardModels.CardView changeCard(CardService target, CardModels.CardView original, boolean complete) {
        return complete ? target.complete(alice, INSTANCE, original.cardId(),
            new CardModels.CompleteCard(original.version(), Card.ProductionMethod.HANDWRITTEN)).block()
            : target.edit(alice, INSTANCE, original.cardId(), edit(original.version(), changedFields())).block();
    }

    private static ImportOrigin importOrigin() {
        return new ImportOrigin("import-batch", 1, "file-sha256", "history.adi", "LOGGER",
            List.of(), List.of());
    }

    private static QsoFields fieldsWithMode(QsoFields fields, String mode) {
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) JsonUtils.mapper().valueToTree(fields);
        json.put("mode", mode);
        return JsonUtils.jsonToObject(json.toString(), QsoFields.class);
    }

    private static QsoFields fieldsWithStation(QsoFields fields, String stationCallsign) {
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) JsonUtils.mapper().valueToTree(fields);
        json.put("stationCallsign", stationCallsign);
        return JsonUtils.jsonToObject(json.toString(), QsoFields.class);
    }

    private static QsoFields historicalFields(String call) {
        return new QsoFields(null, null, null, call, null, null, null,
            null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static QsoFields changedFields() {
        return new QsoFields(LocalDate.of(2026, 10, 19), "00:00:01", "BI1KBU", "BG4ABC/P", "CW", null,
            new BigDecimal("14.100"), null, "OM89", "南京", null, null,
            null, null, null, null, null, null, null, null, null);
    }

    private static CardModels.EditCard edit(Long version, QsoFields fields) {
        return new CardModels.EditCard(version, fields.qsoDate() == null ? null : fields.qsoDate().toString(), fields.timeOn(),
            fields.stationCallsign(), fields.call(), fields.mode(), fields.band(),
            fields.freq() == null ? null : fields.freq().toPlainString(), fields.myCity(), fields.myGridsquare(),
            fields.qth(), fields.address(), fields.gridsquare(),
            fields.callSubject(), fields.myRig(), fields.myAntenna(), fields.myFeedline(),
            fields.txPwr() == null ? null : fields.txPwr().toPlainString(), fields.rig(),
            fields.antenna(), fields.feedline(), fields.rxPwr() == null ? null : fields.rxPwr().toPlainString());
    }

    private static CardModels.EditCard confirmedEdit(Long version, QsoFields fields) {
        var values = edit(version, fields);
        return new CardModels.EditCard(values.version(), values.qsoDate(), values.timeOn(),
            values.stationCallsign(), values.call(), values.mode(), values.band(), values.freq(),
            values.myCity(), values.myGridsquare(), values.qth(), values.address(), values.gridsquare(),
            values.callSubject(), values.myRig(), values.myAntenna(), values.myFeedline(), values.txPwr(),
            values.rig(), values.antenna(), values.feedline(), values.rxPwr(), values.details(), false, true);
    }

    private static CardModels.EditCard editWithDetails(Long version, QsoFields fields, QsoDetails.Input details) {
        var values = edit(version, fields);
        return new CardModels.EditCard(values.version(), values.qsoDate(), values.timeOn(),
            values.stationCallsign(), values.call(), values.mode(), values.band(), values.freq(),
            values.myCity(), values.myGridsquare(), values.qth(), values.address(), values.gridsquare(),
            values.callSubject(), values.myRig(), values.myAntenna(), values.myFeedline(), values.txPwr(),
            values.rig(), values.antenna(), values.feedline(), values.rxPwr(), details, false);
    }

    private static QsoDetails.Input changedCardDetails(QsoDetails details) {
        try {
            var mapper = JsonUtils.mapper();
            var json = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(QsoDetails.Input.from(details));
            json.put("commentIntl", "卡片专用国际备注");
            json.put("myAntennaLength", "13.75");
            return mapper.treeToValue(json, QsoDetails.Input.class);
        } catch (Exception error) {
            throw new IllegalStateException("Test card details JSON conversion failed", error);
        }
    }

    @Test
    void voidKeepsPhysicalConsumptionAndSnapshotButPermitsAnotherEffectiveCardForTheQso() {
        var created = service.create(alice, INSTANCE, request()).block();
        var made = service.complete(alice, INSTANCE, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        var command = new CardModels.VoidCard(made.version(), "卡面打印错误");
        var voided = service.voidCard(alice, INSTANCE, made.cardId(), command).block();
        assertThat(voided.released()).isFalse();
        assertThat(voided.stage()).isEqualTo(Card.Stage.MADE);
        assertThat(voided.production()).isEqualTo(made.production());
        assertThat(voided.qsoSnapshots()).isEqualTo(made.qsoSnapshots());
        assertThat(voided.currentQsoIds()).isEmpty();
        assertThat(voided.voiding().reason()).isEqualTo("卡面打印错误");
        assertThat(service.voidCard(alice, INSTANCE, made.cardId(), command).block()).isEqualTo(voided);
        var next = service.create(alice, INSTANCE, request()).block();
        assertThat(next.cardId()).isNotEqualTo(made.cardId());
        assertThat(next.currentQsoIds()).containsExactly(QSO);
        assertThat(cards.values().stream().filter(card -> !card.getSpec().released())).hasSize(2);
        assertThat(service.actions(alice, INSTANCE, made.cardId()).block().allowed())
            .contains("EDIT_NOTE", "SOFT_DELETE").doesNotContain("EDIT", "COMPLETE", "RELEASE", "PACK", "VOID");
        assertStatus(409, () -> service.release(alice, INSTANCE, made.cardId(), new CardModels.ChangeCard(voided.version())).block());
        assertStatus(409, () -> service.edit(alice, INSTANCE, made.cardId(), edit(voided.version(), changedFields())).block());
        assertThat(events.values().stream().filter(event -> event.action().equals("VOID"))).hasSize(1);
        assertThat(qsos.get(QSO).getSpec().fields().call()).isEqualTo("BG4ABC/P");
    }

    @Test
    void hiddenMadeCardCanBeVoidedButItsBlankStockIsNeverRestored() {
        var created = service.create(alice, INSTANCE, request()).block();
        var made = service.complete(alice, INSTANCE, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        var hidden = service.softDelete(alice, INSTANCE, made.cardId(), new CardModels.ChangeCard(made.version())).block();
        var voided = service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(hidden.version(), "制作损坏")).block();
        assertThat(voided.deleted()).isTrue();
        assertThat(voided.released()).isFalse();
        assertThat(voided.deletion()).isEqualTo(hidden.deletion());
        assertThat(voided.currentQsoIds()).isEmpty();
        assertThat(voided.qsoSnapshots()).isEqualTo(made.qsoSnapshots());
        assertStatus(409, () -> service.release(alice, INSTANCE, made.cardId(), new CardModels.ChangeCard(voided.version())).block());
    }

    @Test
    void voidAuditRecoveryRetainsOriginalFactsAndReservesTheQsoUntilComplete() {
        var created = service.create(alice, INSTANCE, request()).block();
        var made = service.complete(alice, INSTANCE, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        var command = new CardModels.VoidCard(made.version(), "印错");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.voidCard(alice, INSTANCE, made.cardId(), command).block());
        var pending = copy(cards.get(made.cardId()), Card.class);
        assertThat(pending.currentQsoIds()).containsExactly(QSO);
        assertThat(pending.getSpec().released()).isFalse();
        var original = pending.getPendingAudit();
        successfulAudit();
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        var recovered = service.voidCard(alice, INSTANCE, made.cardId(), command).block();
        assertThat(recovered.voiding()).isEqualTo(pending.getVoiding());
        assertThat(recovered.currentQsoIds()).isEmpty();
        assertThat(events.get(original.id())).isEqualTo(original);
        assertThat(recovered.auditPending()).isFalse();
    }

    @Test
    void actionsFailsOnUnavailableParcelIndexWhileDirectStatusRemainsReadable() {
        var created = service.create(alice, INSTANCE, request()).block();
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("parcel index unavailable")));
        assertStatus(503, () -> service.actions(alice, INSTANCE, created.cardId()).block());
        assertThat(service.status(alice, INSTANCE, created.cardId()).block().cardId()).isEqualTo(created.cardId());
    }

    @Test
    void voidRequiresMadeCardCurrentVersionReasonAndManagementPermission() {
        var created = service.create(alice, INSTANCE, request()).block();
        assertStatus(409, () -> service.voidCard(alice, INSTANCE, created.cardId(), new CardModels.VoidCard(created.version(), "错误")).block());
        var made = service.complete(alice, INSTANCE, created.cardId(), new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        assertStatus(400, () -> service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(null, "错误")).block());
        assertStatus(400, () -> service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(made.version(), " ")).block());
        assertStatus(409, () -> service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(created.version(), "错误")).block());
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理权限")))
            .when(callsigns).requireManagement(alice, INSTANCE, PermissionNode.P03);
        assertStatus(403, () -> service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(made.version(), "错误")).block());
        assertThat(cards.get(made.cardId()).getVoiding()).isNull();
        assertThat(cards.get(made.cardId()).getMetadata().getVersion()).isEqualTo(made.version());
    }

    private CardModels.CardView postalCard() {
        var created = service.create(alice, INSTANCE, request()).block();
        var made = service.complete(alice, INSTANCE, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        cards.get(made.cardId()).setPostalDelivery(new Card.PostalDelivery(null, null, List.of()));
        return service.get(alice, INSTANCE, made.cardId()).block();
    }

    @Test
    void anUnconfirmedPostalCardCannotBeVoidedOrPackedAndIsNeverShownAsUnpacked() {
        var made = postalCard();
        var actions = service.actions(alice, INSTANCE, made.cardId()).block();
        assertThat(actions.allowed()).contains("CONFIRM_POSTAL_RECEIPT", "RECALL_POSTAL_DELIVERY")
            .doesNotContain("VOID", "PACK", "RELEASE", "CANCEL_POSTAL_RECALL");
        assertStatus(409, () -> service.voidCard(alice, INSTANCE, made.cardId(),
            new CardModels.VoidCard(made.version(), "不能绕过在途事实")).block());
        assertStatus(409, () -> new com.bi1kbu.qsl.parcel.CardPacking(client)
            .requirePackable(INSTANCE, made.cardId(), made.version(), "BG4ABC").block());
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(cards.values()));
        assertThat(service.list(alice, INSTANCE, CardQuery.of(null, null, null, "DISPATCHED", 1, 20)).block().items())
            .singleElement().satisfies(item -> assertThat(item.delivery()).isEqualTo(CardQuery.Delivery.DISPATCHED));
        assertThat(service.list(alice, INSTANCE, CardQuery.of(null, null, null, "UNPACKED", 1, 20)).block().items()).isEmpty();
        assertThat(service.status(alice, INSTANCE, made.cardId()).block().postalDelivery()).isEqualTo(made.postalDelivery());
        assertThat(made.postalDelivery().dispatchedAt()).isNull();
    }

    @Test
    void manualPostalReceiptPreservesUnknownDispatchAndCardContentAndAllowsVoidWithoutPacking() {
        var made = postalCard();
        var original = copy(cards.get(made.cardId()), Card.class);
        var input = new CardModels.ConfirmPostalReceipt(UUID.randomUUID().toString(), made.version());
        var confirmed = service.confirmPostalReceipt(alice, INSTANCE, made.cardId(), input).block();
        assertThat(confirmed.postalDelivery().receipt().actor()).isEqualTo("alice");
        assertThat(confirmed.postalDelivery().receipt().at()).isNotNull();
        assertThat(confirmed.postalDelivery().dispatchedAt()).isNull();
        assertThat(cards.get(made.cardId()).getSpec()).isEqualTo(original.getSpec());
        assertThat(confirmed.qsoSnapshots()).isEqualTo(made.qsoSnapshots());
        assertThat(confirmed.production()).isEqualTo(made.production());
        assertThat(confirmed.released()).isFalse();
        assertThat(service.confirmPostalReceipt(alice, INSTANCE, made.cardId(), input).block()).isEqualTo(confirmed);
        assertThat(events.values().stream().filter(event -> event.action().equals("CONFIRM_POSTAL_RECEIPT"))).hasSize(1);
        assertThat(service.actions(alice, INSTANCE, made.cardId()).block().allowed())
            .contains("VOID").doesNotContain("PACK", "RECALL_POSTAL_DELIVERY", "CONFIRM_POSTAL_RECEIPT");
        assertStatus(409, () -> service.recallPostalDelivery(alice, INSTANCE, made.cardId(),
            new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), confirmed.version(), null)).block());
        var voided = service.voidCard(alice, INSTANCE, made.cardId(), new CardModels.VoidCard(confirmed.version(), "另制补寄")).block();
        assertThat(voided.postalDelivery()).isEqualTo(confirmed.postalDelivery());
        assertThat(voided.released()).isFalse();
        verify(client, never()).create(any(Parcel.class));
        verify(client, never()).update(any(Parcel.class));
    }

    @Test
    void actualPostalRecallAndItsCorrectionPreserveHistoryAndDoNotChangeStockOrContent() {
        var made = postalCard();
        var input = new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), made.version(), " 原卡已回到手中 ");
        var recalled = service.recallPostalDelivery(alice, INSTANCE, made.cardId(), input).block();
        assertThat(recalled.postalDelivery().recalls()).singleElement().satisfies(recall -> {
            assertThat(recall.note()).isEqualTo("原卡已回到手中");
            assertThat(recall.cancellation()).isNull();
        });
        assertThat(service.recallPostalDelivery(alice, INSTANCE, made.cardId(), input).block()).isEqualTo(recalled);
        assertThat(recalled.qsoSnapshots()).isEqualTo(made.qsoSnapshots());
        assertThat(recalled.production()).isEqualTo(made.production());
        assertThat(service.actions(alice, INSTANCE, made.cardId()).block().allowed())
            .contains("PACK", "VOID", "CANCEL_POSTAL_RECALL").doesNotContain("RECALL_POSTAL_DELIVERY");
        new com.bi1kbu.qsl.parcel.CardPacking(client).requirePackable(INSTANCE, made.cardId(), recalled.version(), "BG4ABC").block();
        var cancellation = new CardModels.CancelPostalRecall(UUID.randomUUID().toString(), recalled.version(), input.requestId(), "登记错误");
        var corrected = service.cancelPostalRecall(alice, INSTANCE, made.cardId(), cancellation).block();
        assertThat(service.cancelPostalRecall(alice, INSTANCE, made.cardId(), cancellation).block()).isEqualTo(corrected);
        assertThat(corrected.postalDelivery().recalls()).singleElement().satisfies(recall -> {
            assertThat(recall.requestId()).isEqualTo(input.requestId());
            assertThat(recall.cancellation().reason()).isEqualTo("登记错误");
        });
        assertThat(corrected.released()).isFalse();
        assertThat(corrected.currentQsoIds()).containsExactly(QSO);
        assertThat(service.actions(alice, INSTANCE, made.cardId()).block().allowed())
            .contains("RECALL_POSTAL_DELIVERY").doesNotContain("PACK", "VOID", "CANCEL_POSTAL_RECALL");
        assertThat(CardDelivery.current(cards.get(made.cardId()), null)).isEqualTo(CardQuery.Delivery.DISPATCHED);
    }

    @Test
    void aLaterParcelEvenAfterRemovalPermanentlyPreventsCancellingOriginalRecall() {
        var made = postalCard();
        var recall = new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), made.version(), null);
        var recalled = service.recallPostalDelivery(alice, INSTANCE, made.cardId(), recall).block();
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata("later-parcel"));
        parcel.setSpec(new Parcel.Spec(null, "later", List.of(new Parcel.ConfirmationGroup("group", INSTANCE,
            "BI1KBU", "BG4ABC", List.of(), "token", null)), null, "alice", CREATED_AT, "alice", CREATED_AT));
        parcel.setAssignments(List.of(new Parcel.Assignment(made.cardId(), "group")));
        var historyOptions = ListOptions.builder().andQuery(run.halo.app.extension.index.query.Queries.equal("allCardIds", made.cardId())).build();
        when(client.listAll(eq(Parcel.class), eq(historyOptions), any(Sort.class))).thenReturn(Flux.just(parcel));
        var command = new CardModels.CancelPostalRecall(UUID.randomUUID().toString(), recalled.version(), recall.requestId(), "不能抹掉重寄历史");
        assertStatus(409, () -> service.cancelPostalRecall(alice, INSTANCE, made.cardId(), command).block());
        assertThat(service.actions(alice, INSTANCE, made.cardId()).block().allowed()).doesNotContain("CANCEL_POSTAL_RECALL");
        assertThat(cards.get(made.cardId()).getPostalDelivery().activeRecall()).isNotNull();
        when(client.listAll(eq(Parcel.class), eq(historyOptions), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index unavailable")));
        assertStatus(503, () -> service.cancelPostalRecall(alice, INSTANCE, made.cardId(), command).block());
        assertStatus(503, () -> service.actions(alice, INSTANCE, made.cardId()).block());
    }

    @Test
    void lateOriginalReceiptDoesNotConfirmTheNewParcelOrUndoActualRecall() {
        var made = postalCard();
        var recall = new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), made.version(), null);
        var recalled = service.recallPostalDelivery(alice, INSTANCE, made.cardId(), recall).block();
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata("later-parcel"));
        parcel.setSpec(new Parcel.Spec(null, "later", List.of(new Parcel.ConfirmationGroup("group", INSTANCE,
            "BI1KBU", "BG4ABC", List.of(made.cardId()), "token", null)),
            new Parcel.Dispatch("POST", null, "alice", CREATED_AT), "alice", CREATED_AT, "alice", CREATED_AT));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.just(parcel));
        var confirmed = service.confirmPostalReceipt(alice, INSTANCE, made.cardId(),
            new CardModels.ConfirmPostalReceipt(UUID.randomUUID().toString(), recalled.version())).block();
        assertThat(confirmed.postalDelivery().receipt()).isNotNull();
        assertThat(confirmed.postalDelivery().recalls().getFirst().cancellation()).isNull();
        assertThat(parcel.getSpec().groups().getFirst().receipt()).isNull();
        assertThat(CardDelivery.current(cards.get(made.cardId()), CardQuery.Delivery.DISPATCHED)).isEqualTo(CardQuery.Delivery.DISPATCHED);
        verify(client, never()).update(any(Parcel.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirm", "recall", "cancel"})
    void postalActionAuditFailureCanResumeAfterServiceRecreationWithoutRepeatingFacts(String action) {
        var made = postalCard();
        String priorRecall = UUID.randomUUID().toString();
        if (action.equals("cancel")) {
            made = service.recallPostalDelivery(alice, INSTANCE, made.cardId(),
                new CardModels.RecallPostalDelivery(priorRecall, made.version(), null)).block();
        }
        String cardId = made.cardId();
        Long version = made.version();
        String requestId = UUID.randomUUID().toString();
        java.util.function.Function<CardService, Mono<CardModels.CardView>> command = worker -> switch (action) {
            case "confirm" -> worker.confirmPostalReceipt(alice, INSTANCE, cardId, new CardModels.ConfirmPostalReceipt(requestId, version));
            case "recall" -> worker.recallPostalDelivery(alice, INSTANCE, cardId, new CardModels.RecallPostalDelivery(requestId, version, "原备注"));
            case "cancel" -> worker.cancelPostalRecall(alice, INSTANCE, cardId, new CardModels.CancelPostalRecall(requestId, version, priorRecall, "原原因"));
            default -> throw new AssertionError(action);
        };
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> command.apply(service).block());
        var saved = copy(cards.get(cardId), Card.class);
        assertThat(saved.getPendingAudit()).isNotNull();
        assertThat(service.actions(alice, INSTANCE, cardId).block().allowed()).isEmpty();
        assertThat(CardDelivery.current(saved, null)).isEqualTo(CardQuery.Delivery.OPERATION_PENDING);
        successfulAudit();
        var completed = command.apply(serviceAfterIndexRebuild()).block();
        assertThat(completed.auditPending()).isFalse();
        assertThat(cards.get(cardId).getPostalDelivery()).isEqualTo(saved.getPostalDelivery());
        assertThat(cards.get(cardId).getSpec()).isEqualTo(saved.getSpec());
        assertThat(events.get(saved.getPendingAudit().id())).isEqualTo(saved.getPendingAudit());
    }

    @Test
    void postalCommandsRequireCurrentAuthorityIdentityVersionAndOriginalShipment() {
        var made = postalCard();
        var confirm = new CardModels.ConfirmPostalReceipt(UUID.randomUUID().toString(), made.version());
        assertStatus(400, () -> service.confirmPostalReceipt(alice, INSTANCE, made.cardId(), new CardModels.ConfirmPostalReceipt("not-uuid", made.version())).block());
        assertStatus(400, () -> service.confirmPostalReceipt(alice, INSTANCE, made.cardId(), new CardModels.ConfirmPostalReceipt(confirm.requestId(), null)).block());
        assertStatus(409, () -> service.confirmPostalReceipt(alice, INSTANCE, made.cardId(), new CardModels.ConfirmPostalReceipt(confirm.requestId(), 0L)).block());
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "管理权限必需"))).when(callsigns).requireCardManagement(alice, INSTANCE);
        assertStatus(403, () -> service.confirmPostalReceipt(alice, INSTANCE, made.cardId(), confirm).block());
        var recall = new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), made.version(), null);
        var recalled = service.recallPostalDelivery(alice, INSTANCE, made.cardId(), recall).block();
        assertStatus(403, () -> service.cancelPostalRecall(alice, INSTANCE, made.cardId(),
            new CardModels.CancelPostalRecall(UUID.randomUUID().toString(), recalled.version(), recall.requestId(), "错误")).block());
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "操作权限必需"))).when(callsigns).requireCardContinuation(alice, INSTANCE);
        assertStatus(403, () -> service.recallPostalDelivery(alice, INSTANCE, made.cardId(), recall).block());
    }

    @Test
    void postalRequestReplayCannotChangeCommandOrActOnAnotherInstance() {
        var made = postalCard();
        var recall = new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), made.version(), "原备注");
        var recalled = service.recallPostalDelivery(alice, INSTANCE, made.cardId(), recall).block();
        assertStatus(409, () -> service.recallPostalDelivery(alice, INSTANCE, made.cardId(),
            new CardModels.RecallPostalDelivery(recall.requestId(), recall.version(), "另一备注")).block());
        assertStatus(409, () -> service.confirmPostalReceipt(alice, INSTANCE, made.cardId(),
            new CardModels.ConfirmPostalReceipt(recall.requestId(), recalled.version())).block());
        assertStatus(400, () -> service.cancelPostalRecall(alice, INSTANCE, made.cardId(),
            new CardModels.CancelPostalRecall(UUID.randomUUID().toString(), recalled.version(), recall.requestId(), " ")).block());
        assertStatus(400, () -> service.cancelPostalRecall(alice, INSTANCE, made.cardId(),
            new CardModels.CancelPostalRecall(UUID.randomUUID().toString(), recalled.version(), "not-a-recall", "原因")).block());
        var authority = callsigns.requireCardContinuation(alice, INSTANCE);
        doReturn(authority).when(callsigns).requireCardContinuation(alice, "other-instance");
        assertStatus(404, () -> service.recallPostalDelivery(alice, "other-instance", made.cardId(), recall).block());
        cards.get(made.cardId()).setPostalDelivery(null);
        assertStatus(409, () -> service.recallPostalDelivery(alice, INSTANCE, made.cardId(), recall).block());
    }

    private CardService serviceAfterIndexRebuild() {
        var restarted = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        restarted.indexesReady();
        return new CardService(client, callsigns, stock, restarted, audit, images, qsoOperations, com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    }

    private void successfulUpdates() {
        when(client.update(any(Card.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Card changed = invocation.getArgument(0);
            Card current = cards.get(changed.getMetadata().getName());
            if (!current.getMetadata().getVersion().equals(changed.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale version");
            }
            return persist(changed, current.getMetadata().getVersion() + 1);
        }));
    }

    @Test
    void readOnlyAccessDoesNotExposeWorkflowActionsOrHiddenCardDetails() {
        var created = service.create(alice, INSTANCE, request()).block();
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(
            Mono.just(new com.bi1kbu.qsl.api.ApiModels.InstancePermissions(
                false, false, false, false, false, false, false, false, false, false, false, false, false)));
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "只读")))
            .when(callsigns).requireOperation(alice, INSTANCE, PermissionNode.P03);
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().cardId()).isEqualTo(created.cardId());
        assertThat(service.actions(alice, INSTANCE, created.cardId()).block().allowed()).isEmpty();
        assertThat(service.note(alice, INSTANCE, created.cardId()).block().text()).isNull();
        assertStatus(403, () -> service.editNote(alice, INSTANCE, created.cardId(),
            new CardModels.EditNote(created.version(), "只读不能改")).block());

        // A hidden record remains in storage; knowing its ID must not bypass the controlled list.
        service.softDelete(alice, INSTANCE, created.cardId(), new CardModels.ChangeCard(created.version())).block();
        assertStatus(403, () -> service.get(alice, INSTANCE, created.cardId()).block());
        assertStatus(403, () -> service.status(alice, INSTANCE, created.cardId()).block());
        assertStatus(403, () -> service.actions(alice, INSTANCE, created.cardId()).block());
        assertStatus(403, () -> service.deleted(alice, INSTANCE, 1, 20).block());
        assertStatus(403, () -> service.note(alice, INSTANCE, created.cardId()).block());
    }

    @Test
    void hiddenCardReadPermissionAllowsInspectionWithoutBusinessWrites() {
        var created = service.create(alice, INSTANCE, request()).block();
        var hidden = service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(
            Mono.just(new com.bi1kbu.qsl.api.ApiModels.InstancePermissions(
                false, false, false, false, false, false, false, true, true, false, true, true, true)));
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "实例已封锁，业务写入暂停")))
            .when(callsigns).requireOperation(alice, INSTANCE, PermissionNode.P03);
        assertThat(service.get(alice, INSTANCE, created.cardId()).block().cardId()).isEqualTo(created.cardId());
        assertThat(service.status(alice, INSTANCE, created.cardId()).block().deleted()).isTrue();
        assertThat(service.actions(alice, INSTANCE, created.cardId()).block().allowed()).isEmpty();
        assertStatus(403, () -> service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(hidden.version())).block());
        assertThat(cards.get(created.cardId()).getSpec()).isEqualTo(before.getSpec());
        assertThat(cards.get(created.cardId()).getMetadata().getVersion()).isEqualTo(before.getMetadata().getVersion());
    }

    @Test
    void operationPermissionCanReleaseButCannotSoftDelete() {
        var created = service.create(alice, INSTANCE, request()).block();
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(
            Mono.just(new com.bi1kbu.qsl.api.ApiModels.InstancePermissions(
                false, false, false, false, true, false, false, false, true, true, false, false, true)));
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要管理权限")))
            .when(callsigns).requireManagement(alice, INSTANCE, PermissionNode.P03);
        var actions = service.actions(alice, INSTANCE, created.cardId()).block();
        assertThat(actions.allowed()).contains("RELEASE").doesNotContain("SOFT_DELETE");
        assertStatus(403, () -> service.softDelete(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block());
        var released = service.release(alice, INSTANCE, created.cardId(),
            new CardModels.ChangeCard(created.version())).block();
        assertThat(released.released()).isTrue();
        assertThat(released.deleted()).isFalse();
    }

    @Test
    void independentNoteChangesDoNotRewriteContentAndKeepBeforeAfterAudit() {
        var created = service.create(alice, INSTANCE, request()).block();
        var before = copy(cards.get(created.cardId()), Card.class);
        var empty = service.note(alice, INSTANCE, created.cardId()).block();
        assertThat(empty.text()).isNull();
        assertThat(empty.updatedAt()).isNull();
        assertThat(empty.updatedBy()).isNull();
        var saved = service.editNote(alice, INSTANCE, created.cardId(),
            new CardModels.EditNote(created.version(), "  卡面网格有误\n以原日志核对  ")).block();
        assertThat(saved.text()).isEqualTo("卡面网格有误\n以原日志核对");
        assertThat(saved.updatedBy()).isEqualTo("alice");
        assertThat(saved.updatedAt()).isNotNull();
        var stored = cards.get(created.cardId());
        assertThat(stored.getSpec()).isEqualTo(before.getSpec());
        assertThat(stored.getImage()).isEqualTo(before.getImage());
        assertThat(stored.getProduction()).isEqualTo(before.getProduction());
        assertThat(stored.getVoiding()).isEqualTo(before.getVoiding());
        assertThat(lastEvent(created.cardId(), "MANUAL_NOTE").changes())
            .containsExactly(new AuditEvent.Change("note.text", null, saved.text()));
        assertThat(JsonUtils.mapper().valueToTree(service.get(alice, INSTANCE, created.cardId()).block()).has("note"))
            .isFalse();
        assertThat(service.editNote(alice, INSTANCE, created.cardId(),
            new CardModels.EditNote(saved.version(), saved.text())).block()).isEqualTo(saved);
        var cleared = service.editNote(alice, INSTANCE, created.cardId(),
            new CardModels.EditNote(saved.version(), "   ")).block();
        assertThat(cleared.text()).isNull();
        assertThat(cleared.updatedBy()).isEqualTo("alice");
        assertThat(lastEvent(created.cardId(), "MANUAL_NOTE").changes())
            .containsExactly(new AuditEvent.Change("note.text", saved.text(), null));
        assertThat(cards.get(created.cardId()).getSpec()).isEqualTo(before.getSpec());
        verify(client, never()).update(any(Qso.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATION", "VOIDED", "MADE", "DELETED", "RELEASED"})
    void noteCanBeMaintainedInEveryExistingCardState(String state) {
        var current = service.create(alice, INSTANCE, request()).block();
        if (state.equals("MADE") || state.equals("VOIDED")) {
            current = service.complete(alice, INSTANCE, current.cardId(),
                new CardModels.CompleteCard(current.version(), Card.ProductionMethod.HANDWRITTEN)).block();
        }
        if (state.equals("VOIDED")) {
            current = service.voidCard(alice, INSTANCE, current.cardId(),
                new CardModels.VoidCard(current.version(), "测试作废")).block();
        } else if (state.equals("DELETED")) {
            current = service.softDelete(alice, INSTANCE, current.cardId(),
                new CardModels.ChangeCard(current.version())).block();
        } else if (state.equals("RELEASED")) {
            current = service.release(alice, INSTANCE, current.cardId(),
                new CardModels.ChangeCard(current.version())).block();
        }
        var before = copy(cards.get(current.cardId()), Card.class);
        assertThat(service.actions(alice, INSTANCE, current.cardId()).block().allowed()).contains("EDIT_NOTE");
        var note = service.editNote(alice, INSTANCE, current.cardId(),
            new CardModels.EditNote(current.version(), "本状态的独立说明")).block();
        assertThat(service.note(alice, INSTANCE, current.cardId()).block()).isEqualTo(note);
        assertThat(cards.get(current.cardId()).getSpec()).isEqualTo(before.getSpec());
        assertThat(cards.get(current.cardId()).getProduction()).isEqualTo(before.getProduction());
        assertThat(cards.get(current.cardId()).getVoiding()).isEqualTo(before.getVoiding());
    }

    @Test
    void noteValidatesLengthVersionOwnershipAndCurrentPermission() {
        var card = service.create(alice, INSTANCE, request()).block();
        assertStatus(400, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(null, "说明")).block());
        assertStatus(400, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(card.version(), "文".repeat(2001))).block());
        var note = service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(card.version(), "文".repeat(2000))).block();
        assertStatus(409, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(card.version(), "过期覆盖")).block());
        assertStatus(404, () -> service.editNote(alice, INSTANCE, "missing-card",
            new CardModels.EditNote(1L, "不存在")).block());
        assertStatus(403, () -> service.note(alice, "foreign-instance", card.cardId()).block());
        doReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "实例已封锁")))
            .when(callsigns).requireOperation(alice, INSTANCE, PermissionNode.P03);
        assertStatus(403, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(note.version(), "禁止写入")).block());
        assertThat(service.note(alice, INSTANCE, card.cardId()).block()).isEqualTo(note);
    }

    @Test
    void noteAuditFailureIsDurableAndRecoveryPreservesOriginalNoteFacts() {
        var card = service.create(alice, INSTANCE, request()).block();
        var before = cards.get(card.cardId()).getSpec();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));
        assertStatus(503, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(card.version(), "已保存待补说明")).block());
        var stored = cards.get(card.cardId());
        var note = stored.getNote();
        var event = stored.getPendingAudit();
        assertThat(note.text()).isEqualTo("已保存待补说明");
        assertThat(event.action()).isEqualTo("MANUAL_NOTE");
        assertThat(stored.getSpec()).isEqualTo(before);
        assertStatus(409, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(stored.getMetadata().getVersion(), "不可覆盖")).block());
        assertStatus(503, () -> service.note(alice, INSTANCE, card.cardId()).block());
        successfulAudit();
        service.retryAudit(alice, INSTANCE, card.cardId()).block();
        assertThat(cards.get(card.cardId()).getNote()).isEqualTo(note);
        assertThat(cards.get(card.cardId()).getSpec()).isEqualTo(before);
        assertThat(events.get(event.id())).isEqualTo(event);
        assertThat(events.values().stream().filter(value -> value.action().equals("MANUAL_NOTE"))).hasSize(1);
    }

    @Test
    void noteCannotInvalidateAnUnfinishedParcelReturnOrIgnoreRelationReadFailure() {
        var card = service.create(alice, INSTANCE, request()).block();
        var parcel = new Parcel();
        parcel.setMetadata(RequestIdentity.metadata("parcel-a"));
        parcel.setSpec(new Parcel.Spec(null, "test", List.of(new Parcel.ConfirmationGroup("group-a",
            INSTANCE, "BI1KBU", "BG4ABC", List.of(card.cardId()), "test", null)),
            null, "alice", CREATED_AT, "alice", CREATED_AT));
        parcel.setPendingAudit(new AuditEvent("pending", CREATED_AT, "alice", INSTANCE, "Parcel", "parcel-a", "REMOVE_CARD", List.of()));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(parcel));
        assertStatus(409, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(card.version(), "锁定中不写")).block());
        assertThat(service.actions(alice, INSTANCE, card.cardId()).block().allowed()).doesNotContain("EDIT_NOTE");
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index unavailable")));
        assertStatus(503, () -> service.editNote(alice, INSTANCE, card.cardId(),
            new CardModels.EditNote(card.version(), "不能假定无锁")).block());
        assertThat(cards.get(card.cardId()).getNote()).isNull();
    }

    private AuditEvent lastEvent(String cardId, String action) {
        return events.values().stream().filter(event -> cardId.equals(event.objectId()) && action.equals(event.action()))
            .reduce((previous, current) -> current).orElseThrow();
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            events.putIfAbsent(event.id(), event);
        }));
    }

    private StockModels.DesignInventory inventory(long available) {
        return new StockModels.DesignInventory(DESIGN, 180, 180 - available, 180 - available,
            0, 0, 0, available, Math.max(0, available), available < 0);
    }

    private Card persist(Card input, long version) {
        Card stored = copy(input, Card.class);
        stored.getMetadata().setVersion(version);
        cards.put(stored.getMetadata().getName(), stored);
        return copy(stored, Card.class);
    }

    private static CardModels.CreateCard request() {
        return new CardModels.CreateCard(UUID.randomUUID().toString(), DESIGN, List.of(QSO));
    }

    private static Qso qso(String callsignId, String id, String counterpart) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.setSpec(new Qso.Spec(callsignId, "activity-a",
            new QsoFields(LocalDate.of(2026, 10, 18), "12:34", "BI1KBU/P", counterpart,
                "FT8", "20m", new BigDecimal("14.074000"), "北京", null, null,
                "上海邮寄地址", null,
            null, null, null, null, null, null, null, null, null), "alice", CREATED_AT, "alice", CREATED_AT));
        return qso;
    }

    private static <T> T copy(T value, Class<T> type) {
        try {
            var mapper = JsonUtils.mapper();
            return mapper.treeToValue(mapper.valueToTree(value), type);
        } catch (Exception error) {
            throw new IllegalStateException("Test storage JSON round trip failed", error);
        }
    }

    private static void assertStatus(int expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
