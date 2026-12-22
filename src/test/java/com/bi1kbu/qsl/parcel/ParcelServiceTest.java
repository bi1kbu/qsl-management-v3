package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class ParcelServiceTest {
    private static final String INSTANCE = "instance-a";
    private static final Instant ORIGINAL = Instant.parse("2026-10-20T00:00:00Z");
    private final com.bi1kbu.qsl.qso.QsoOperations qsoOperations = new com.bi1kbu.qsl.qso.QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final List<com.bi1kbu.qsl.papermail.PaperMailEvent> mailEvents = new java.util.ArrayList<>();
    private final ParcelService service = new ParcelService(client, callsigns, operations, audit,
        new CardPacking(client), (mailActor, mailEvent) -> Mono.fromRunnable(() -> mailEvents.add(mailEvent)));
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, Parcel> parcels = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private CallsignInstance instance;
    private Card card;

    @BeforeEach
    void storage() {
        when(callsigns.permissions(any(Actor.class), any(CallsignInstance.class))).thenReturn(
            Mono.just(new com.bi1kbu.qsl.api.ApiModels.InstancePermissions(
                true, true, true, true, true, true, true, true, true, true, true, true, true)));
        when(callsigns.cardPermissions(any(Actor.class), any(CallsignInstance.class)))
            .thenAnswer(call -> callsigns.permissions(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireAccessible(any(Actor.class), any(String.class))).thenReturn(
            Mono.error(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "无权访问此呼号实例")));
        when(callsigns.requireOperation(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireAuditRecovery(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(callsigns.requireManagement(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireCardAccessible(any(Actor.class), anyString()))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireCardContinuation(any(Actor.class), anyString()))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1), PermissionNode.P03));
        when(callsigns.requireCardManagement(any(Actor.class), anyString()))
            .thenAnswer(call -> callsigns.requireManagement(call.getArgument(0), call.getArgument(1), PermissionNode.P03));
        when(callsigns.requireCardAuditRecovery(any(Actor.class), anyString()))
            .thenAnswer(call -> callsigns.requireAuditRecovery(call.getArgument(0), call.getArgument(1), PermissionNode.P03));
        when(callsigns.requireParcelAdministrator(any(Actor.class))).thenAnswer(call -> {
            Actor actor = call.getArgument(0);
            return actor.superuser() ? Mono.just(actor) : Mono.error(new ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "需要超管"));
        });
        operations.indexesReady();
        qsoOperations.indexesReady();
        successfulAudit();
        instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(INSTANCE));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "activity-a", true,
            false, "alice", ORIGINAL, "alice", ORIGINAL, null, 0));
        when(callsigns.requireAccessible(alice, INSTANCE)).thenAnswer(value -> Mono.just(instance));
        when(client.fetch(eq(CallsignInstance.class), eq(INSTANCE))).thenAnswer(value -> Mono.just(instance));
        card = new Card();
        card.setMetadata(RequestIdentity.metadata("card-a"));
        card.getMetadata().setVersion(9L);
        card.setSpec(new Card.Spec(INSTANCE, "design-a", "卡款", List.of(
            new Card.QsoSnapshot("qso-a", "activity-a", new QsoFields(LocalDate.of(2026, 10, 19),
                "12:34", "BI1KBU/P", "BG4ABC/P", "FT8", "20m", new BigDecimal("14.074"),
                "北京", "OM89", "上海", "原卡私人地址", "PM01",
            null, null, null, null, null, null, null, null, null), null)), Card.Stage.MADE,
            false, false, null, null, "alice", ORIGINAL, "alice", ORIGINAL));
        card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, "alice", ORIGINAL));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(value ->
            "card-a".equals(value.getArgument(1)) ? Mono.just(copy(card, Card.class)) : Mono.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.fetch(eq(Parcel.class), anyString())).thenAnswer(value -> Mono.defer(() -> {
            var parcel = parcels.get(value.getArgument(1));
            return parcel == null ? Mono.empty() : Mono.just(copy(parcel, Parcel.class));
        }));
        when(client.countBy(eq(Parcel.class), any(ListOptions.class))).thenAnswer(value ->
            Mono.fromSupplier(() -> parcels.values().stream()
                .filter(parcel -> parcel.relatedCardIds().contains("card-a")).count()));
        when(client.create(any(Parcel.class))).thenAnswer(value -> Mono.fromSupplier(() ->
            persist(value.getArgument(0), 1L)));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(value ->
            Flux.defer(() -> Flux.fromIterable(parcels.values().stream()
                .filter(parcel -> value.<ListOptions>getArgument(1).equals(ListOptions.builder()
                    .andQuery(run.halo.app.extension.index.query.Queries.equal("allCardIds", "card-a")).build())
                    ? parcel.allCardIds().contains("card-a") : parcel.relatedCardIds().contains("card-a"))
                .map(parcel -> copy(parcel, Parcel.class)).toList())));
        when(client.update(any(Card.class))).thenAnswer(value -> Mono.fromSupplier(() -> {
            Card changed = value.getArgument(0);
            if (!card.getMetadata().getVersion().equals(changed.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale card");
            }
            card = copy(changed, Card.class);
            card.getMetadata().setVersion(card.getMetadata().getVersion() + 1);
            return copy(card, Card.class);
        }));
        successfulUpdates();
    }

    @Test
    void dispatchPersistsOneMailEventPerContactGroupAndDoesNotCreateItOnPacking() {
        var created = service.create(alice, INSTANCE, new ParcelModels.CreateParcel(UUID.randomUUID().toString(),
            "card-a", 9L, "bg4abc", "接收人", null, "地址", null, null, null, "recipient@example.test")).block();
        assertThat(mailEvents).isEmpty();
        var sent = dispatch(created);
        var parcel = parcels.get(sent.parcelId());
        assertThat(mailEvents).hasSize(1);
        var event = mailEvents.getFirst();
        assertThat(parcel.getPaperMailEvents()).containsExactly(event);
        var group = parcel.getSpec().groups().getFirst();
        assertThat(event.email()).isEqualTo(parcel.groupEmail(group.groupId()));
        assertThat(event.cardIds()).containsExactlyElementsOf(group.cardIds());
        assertThat(event.receiptPath()).isEqualTo("/receipt#" + sent.parcelId() + "/" + group.groupId() + "/" + group.token());
        assertThat(event.occurredAt()).isEqualTo(parcel.getSpec().dispatch().at());
    }

    @Test
    void createRetainsIndependentContactAndOnlyOneCurrentMembership() {
        var created = create();
        assertThat(created.recipient()).isEqualTo("接收人");
        assertThat(created.addressLine1()).isEqualTo("北京市海淀区");
        assertThat(created.addressLine2()).isEqualTo("本次寄送地址");
        assertThat(created.email()).isNull();
        assertThat(created.groups()).singleElement().satisfies(group -> {
            assertThat(group.recipientCallsign()).isEqualTo("BG4ABC");
            assertThat(group.senderCallsign()).isEqualTo("BI1KBU");
            assertThat(group.cardIds()).containsExactly("card-a");
        });
        assertThat(parcels.get(created.parcelId()).getSpec().currentCardIds()).containsExactly("card-a");
        assertStatus(409, () -> create());
        assertThat(card.getSpec().qsoSnapshots().getFirst().fields().address()).isEqualTo("原卡私人地址");
        verify(client, never()).update(any(Card.class));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void requestIdentityUsesOriginalCommandAfterContactWasEdited() {
        var request = request();
        var created = service.create(alice, INSTANCE, request).block();
        var edited = service.edit(alice, INSTANCE, created.parcelId(),
            new ParcelModels.EditParcel(created.version(), "新收件人", "北京市东城区", "新地址", null, null, null, null)).block();
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(edited);
        var envelope = new PrintParcelService(client, callsigns, operations, audit)
            .get(alice, INSTANCE, created.parcelId()).block();
        assertThat(envelope.addressLine1()).isEqualTo("北京市东城区");
        assertThat(envelope.addressLine2()).isEqualTo("新地址");
        assertThat(events.values()).filteredOn(event -> event.action().equals("EDIT_CONTACT"))
            .singleElement().satisfies(event -> assertThat(event.changes()).contains(
                new AuditEvent.Change("addressLine1", "北京市海淀区", "北京市东城区"),
                new AuditEvent.Change("addressLine2", "本次寄送地址", "新地址")));
        assertStatus(409, () -> service.create(alice, INSTANCE, new ParcelModels.CreateParcel(
            request.requestId(), request.cardId(), 9L, "BG4ABC", "接收人", "北京市东城区", "本次寄送地址",
            null, null, null, null)).block());
        assertThat(parcels).hasSize(1);
    }

    @Test
    void staleCardAndParcelVersionsAreRejected() {
        var request = request();
        assertStatus(409, () -> service.create(alice, INSTANCE, new ParcelModels.CreateParcel(
            request.requestId(), "card-a", 8L, "BG4ABC", "接收人", null, "地址", null, null, null, null)).block());
        var created = create();
        assertStatus(409, () -> service.edit(alice, INSTANCE, created.parcelId(),
            new ParcelModels.EditParcel(0L, "人", null, "地址", null, null, null, null)).block());
        assertStatus(409, () -> service.dispatch(alice, INSTANCE, created.parcelId(),
            new ParcelModels.DispatchParcel(0L, "邮寄", null)).block());
        assertThat(parcels.get(created.parcelId()).getSpec().dispatch()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"creation", "productionMissing", "released", "deleted", "pending", "otherInstance"})
    void unusableCardCannotBePacked(String reason) {
        var spec = card.getSpec();
        card.setSpec(new Card.Spec(reason.equals("otherInstance") ? "other" : INSTANCE,
            spec.cardDesignId(), spec.designName(), spec.qsoSnapshots(),
            reason.equals("creation") ? Card.Stage.CREATION : Card.Stage.MADE,
            reason.equals("released"), reason.equals("deleted"), null, null,
            "alice", ORIGINAL, "alice", ORIGINAL));
        if (reason.equals("productionMissing")) { card.setProduction(null); }
        if (reason.equals("pending")) { card.setPendingAudit(new AuditEvent("card-a:create", ORIGINAL,
            "alice", INSTANCE, "Card", "card-a", "CREATE", List.of())); }
        assertStatus(reason.equals("otherInstance") ? 404 : 409, () -> create());
        assertThat(parcels).isEmpty();
    }

    @Test
    void dispatchRetryRetainsFirstActorTimeAndRejectsDifferentFactsOrContactEdits() {
        var created = create();
        var request = new ParcelModels.DispatchParcel(created.version(), "挂号信", "ABC123");
        var sent = service.dispatch(alice, INSTANCE, created.parcelId(), request).block();
        assertThat(service.dispatch(alice, INSTANCE, created.parcelId(), request).block()).isEqualTo(sent);
        assertThat(events.values().stream().filter(event -> event.action().equals("DISPATCH"))).hasSize(1);
        assertStatus(409, () -> service.dispatch(alice, INSTANCE, created.parcelId(),
            new ParcelModels.DispatchParcel(sent.version(), "快递", "ABC123")).block());
        assertStatus(409, () -> service.edit(alice, INSTANCE, created.parcelId(),
            new ParcelModels.EditParcel(sent.version(), "人", null, "地址", null, null, null, null)).block());
    }

    @Test
    void publicViewContainsOnlyAllowedSnapshotFieldsAndViewingDoesNotConfirm() {
        var created = create();
        assertStatus(409, () -> service.link(alice, INSTANCE, created.parcelId()).block());
        var beforeDispatch = access(created.parcelId(), null);
        assertStatus(404, () -> service.publicView(beforeDispatch).block());
        var sent = dispatch(created);
        var publicView = service.publicView(access(sent.parcelId(), null)).block();
        var json = JsonUtils.mapper().valueToTree(publicView).toString();
        assertThat(publicView.confirmedAt()).isNull();
        assertThat(publicView.cards()).singleElement().satisfies(item -> {
            assertThat(item.cardId()).isEqualTo("card-a");
            assertThat(item.qsos()).containsExactly(new ParcelModels.PublicQso("2026-10-19", "FT8", "20m"));
        });
        assertThat(json).doesNotContain("address", "email", "phone", "groupId", "parcelId", "timeOn", "freq", "qso-a");
        assertThat(parcels.get(sent.parcelId()).getSpec().groups().getFirst().receipt()).isNull();
        assertThat(events.values().stream().filter(event -> event.action().equals("READ_RECEIPT"))).hasSize(1);
    }

    @Test
    void confirmRequiresExplicitAcknowledgementAndIsIdempotentAfterSoftDelete() {
        var sent = dispatch(create());
        var access = access(sent.parcelId(), "ALL_RECEIVED");
        assertStatus(400, () -> service.confirm(access(sent.parcelId(), null)).block());
        card.setSpec(card.getSpec().deletedBy("alice", Instant.now()));
        var first = service.confirm(access).block();
        assertThat(first.confirmedAt()).isNotNull();
        assertThat(service.confirm(access).block()).isEqualTo(first);
        assertThat(service.publicView(access).block()).isEqualTo(first);
        assertThat(events.values().stream().filter(event -> event.action().equals("CONFIRM_RECEIPT"))).hasSize(1);
        assertThat(parcels.get(sent.parcelId()).getSpec().currentCardIds()).containsExactly("card-a");
        verify(client, never()).update(any(Card.class));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void credentialsAreCheckedAndBlockingDoesNotStopExistingCardConfirmation() {
        var sent = dispatch(create());
        var access = access(sent.parcelId(), "ALL_RECEIVED");
        assertStatus(404, () -> service.publicView(new ParcelModels.PublicAccess(sent.parcelId(),
            access.groupId(), "A".repeat(43), null)).block());
        assertStatus(404, () -> service.confirm(new ParcelModels.PublicAccess(sent.parcelId(),
            "wrong-group", access.token(), "ALL_RECEIVED")).block());
        service.publicView(access).block();
        var spec = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(),
            spec.defaultActivityId(), true, true, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), spec.ownerAccountCreatedAt(), spec.grantGeneration()));
        assertThat(service.publicView(access).block().confirmedAt()).isNull();
        assertThat(service.confirm(access).block().confirmedAt()).isNotNull();
    }

    @Test
    void normalDtosAndAuditNeverExposeTokenAndLinkUsesFragment() {
        var sent = dispatch(create());
        var access = access(sent.parcelId(), null);
        var link = service.link(alice, INSTANCE, sent.parcelId()).block();
        assertThat(link.path()).isEqualTo("/apis/api.qsl.halo.run/v1alpha1/receipt#"
            + sent.parcelId() + "/" + access.groupId() + "/" + access.token());
        assertThat(JsonUtils.mapper().valueToTree(sent).toString()).doesNotContain(access.token(), "token");
        assertThat(JsonUtils.mapper().valueToTree(service.status(alice, INSTANCE, sent.parcelId()).block()).toString())
            .doesNotContain(access.token(), "token", "address");
        assertThat(JsonUtils.mapper().valueToTree(events).toString()).doesNotContain(access.token());
    }

    @Test
    void creationAuditFailurePersistsOriginalEventAndRecoversWithSameRequest() {
        var request = request();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.create(alice, INSTANCE, request).block());
        var stored = parcels.values().iterator().next();
        var originalEvent = stored.getPendingAudit();
        assertThat(originalEvent).isNotNull();
        assertThat(service.status(alice, INSTANCE, stored.getMetadata().getName()).block().auditPending()).isTrue();
        successfulAudit();
        var recovered = service.create(alice, INSTANCE, request).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events.get(originalEvent.id())).isEqualTo(originalEvent);
        assertThat(parcels).hasSize(1);
    }

    @Test
    void confirmationAuditFailureRetainsFactAndRetryDoesNotRefreshReceiptTime() {
        var sent = dispatch(create());
        var access = access(sent.parcelId(), "ALL_RECEIVED");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.confirm(access).block());
        var stored = parcels.get(sent.parcelId());
        var receipt = stored.getSpec().groups().getFirst().receipt();
        assertThat(stored.getPendingAudit().action()).isEqualTo("CONFIRM_RECEIPT");
        successfulAudit();
        assertThat(service.confirm(access).block().confirmedAt()).isEqualTo(receipt.at());
        assertThat(parcels.get(sent.parcelId()).getPendingAudit()).isNull();
    }

    @Test
    void unknownWriteOutcomePausesFurtherIndexDependentOperationsUntilRebuild() {
        when(client.create(any(Parcel.class))).thenReturn(Mono.error(new IllegalStateException("unknown DB outcome")));
        assertStatus(503, () -> create());
        when(client.create(any(Parcel.class))).thenAnswer(value -> Mono.fromSupplier(() -> persist(value.getArgument(0), 1L)));
        assertStatus(503, () -> create());
        operations.indexesReady();
        assertThat(create()).isNotNull();
    }

    @Test
    void missingIndexCountCannotBeTreatedAsZero() {
        when(client.countBy(eq(Parcel.class), any(ListOptions.class))).thenReturn(Mono.empty());
        assertStatus(503, () -> create());
        assertThat(parcels).isEmpty();
    }

    @Test
    void importantReadAuditFailureWithholdsContactAndPublicContent() {
        var sent = dispatch(create());
        when(audit.append(any())).thenReturn(Mono.error(new ResponseStatusException(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "audit unavailable")));
        assertStatus(503, () -> service.get(alice, INSTANCE, sent.parcelId()).block());
        assertStatus(503, () -> service.link(alice, INSTANCE, sent.parcelId()).block());
        assertStatus(503, () -> service.publicView(access(sent.parcelId(), null)).block());
        assertThat(service.status(alice, INSTANCE, sent.parcelId()).block()).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"BG4ABC/P", "BG4 ABC", "BG4\tABC", "BG4\u00a0ABC"})
    void finalRecipientRequiresManuallyConfirmedMainCallsign(String input) {
        assertStatus(400, () -> ParcelService.recipientCallsign(input));
    }

    @Test
    void contactRequiresRecipientAndAddressButAllowsAllOptionalValuesUnknown() {
        assertStatus(400, () -> ParcelService.contact(null, null, "地址", null, null, null, null));
        assertStatus(400, () -> ParcelService.contact("人", "北京市", "  ", null, null, null, null));
        assertStatus(400, () -> ParcelService.contact("人", "省\n市", "地址", null, null, null, null));
        assertStatus(400, () -> ParcelService.contact("人", null, "街道\r楼号", null, null, null, null));
        assertStatus(400, () -> ParcelService.contact("人", null, "地址", null, "甲\r\n乙", null, null));
        assertThat(ParcelService.contact(" 人 ", null, " 地址 ", " ", null, null, null))
            .isEqualTo(new Parcel.Contact("人", null, "地址", null, null, null, null));
        assertThat(ParcelService.recipientCallsign(" bg4abc ")).isEqualTo("BG4ABC");
    }

    @Test
    void ordinaryUserAndOtherInstanceCannotAccessParcel() {
        assertStatus(403, () -> service.create(new Actor("visitor", false, false, false), INSTANCE, request()).block());
        var created = create();
        when(callsigns.requireAccessible(alice, "other-instance")).thenReturn(Mono.just(instance));
        assertStatus(404, () -> service.get(alice, "other-instance", created.parcelId()).block());
    }

    @Test
    void removalTerminatesEmptyParcelKeepsCardFrozenAndCanRepackWithoutNewConsumption() {
        var created = create();
        var original = copy(card, Card.class);
        var command = returnCommand(created);
        var removed = service.removeCard(alice, INSTANCE, created.parcelId(), command).block();
        assertThat(removed.terminated()).isTrue();
        assertThat(removed.removals()).hasSize(1);
        assertThat(card.getSpec()).isEqualTo(original.getSpec());
        assertThat(card.getProduction()).isEqualTo(original.getProduction());
        assertThat(card.getMetadata().getVersion()).isEqualTo(original.getMetadata().getVersion());
        assertThat(card.currentQsoIds()).containsExactly("qso-a");
        assertStatus(409, () -> service.dispatch(alice, INSTANCE, created.parcelId(), new ParcelModels.DispatchParcel(removed.version(), "post", null)).block());
        var repacked = service.create(alice, INSTANCE, new ParcelModels.CreateParcel(UUID.randomUUID().toString(),
            "card-a", card.getMetadata().getVersion(), "BG4ABC", "收件人", "北京市东城区", "新地址", null, null, null, null)).block();
        assertThat(service.removeCard(alice, INSTANCE, created.parcelId(), command).block()).isEqualTo(removed);
        assertThat(repacked.parcelId()).isNotEqualTo(created.parcelId());
        assertThat(cardService().actions(alice, INSTANCE, "card-a").block().allowed()).doesNotContain("EDIT", "RELEASE");
        assertThat(service.forCard(alice, INSTANCE, "card-a").block().history()).hasSize(2);
        assertThat(card.getSpec().released()).isFalse();
    }

    @Test
    void hiddenMultiQsoCardMayBeRemovedAndVoidedButRetainsEveryHistoricalSnapshotAndConsumption() {
        multiQsoCard(); var snapshots = card.getSpec().qsoSnapshots();
        var created = create(); var cards = cardService();
        var hidden = cards.softDelete(alice, INSTANCE, "card-a", new CardModels.ChangeCard(card.getMetadata().getVersion())).block();
        assertThat(hidden.currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        service.removeCard(alice, INSTANCE, created.parcelId(), returnCommand(created)).block();
        var voided = cards.voidCard(alice, INSTANCE, "card-a", new CardModels.VoidCard(card.getMetadata().getVersion(), "印刷错误")).block();
        assertThat(voided.currentQsoIds()).isEmpty();
        assertThat(voided.deleted()).isTrue(); assertThat(voided.released()).isFalse();
        assertThat(voided.deletion()).isEqualTo(hidden.deletion());
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertStatus(409, () -> cards.release(alice, INSTANCE, "card-a", new CardModels.ChangeCard(voided.version())).block());
    }

    @Test
    void dispatchedParcelAndCardRejectOrdinaryReturnsAndReleaseEvenAfterSoftDelete() {
        multiQsoCard();
        var sent = dispatch(create());
        var cards = cardService();
        var snapshots = card.getSpec().qsoSnapshots();
        var deleted = cards.softDelete(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(card.getMetadata().getVersion())).block();
        var frozenSpec = card.getSpec();
        var frozenProduction = card.getProduction();
        var frozenParcel = parcels.get(sent.parcelId()).getSpec();
        assertThat(deleted.currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        for (String qsoId : List.of("qso-a", "qso-b")) {
            assertStatus(409, () -> cards.editSnapshot(alice, INSTANCE, "card-a", qsoId,
                new CardModels.EditCard(deleted.version(), "2026-10-19", "12:34", "BI1KBU/P",
                    "BG4ABC/P", "FT8", "20m", null, "北京", null, "上海", null, null,
                    null, null, null, null, null, null, null, null, null)).block());
        }
        assertStatus(409, () -> service.removeCard(alice, INSTANCE, sent.parcelId(),
            new ParcelModels.MoveCard(UUID.randomUUID().toString(), sent.version(), "card-a", deleted.version())).block());
        assertStatus(409, () -> cards.release(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(deleted.version())).block());
        assertStatus(409, () -> cards.voidCard(alice, INSTANCE, "card-a", new CardModels.VoidCard(deleted.version(), "错误")).block());
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).containsExactlyInAnyOrder("EDIT_NOTE", "RECALL_CARD");
        var note = cards.editNote(alice, INSTANCE, "card-a",
            new CardModels.EditNote(deleted.version(), "交付后补充说明")).block();
        assertThat(note.text()).isEqualTo("交付后补充说明");
        assertThat(cards.note(alice, INSTANCE, "card-a").block()).isEqualTo(note);
        assertThat(card.getSpec()).isEqualTo(frozenSpec);
        assertThat(card.getProduction()).isEqualTo(frozenProduction);
        assertThat(parcels.get(sent.parcelId()).getSpec()).isEqualTo(frozenParcel);
        assertThat(card.currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertThat(card.getSpec().released()).isFalse();
        assertThat(parcels.get(sent.parcelId()).getSpec().currentCardIds()).containsExactly("card-a");
        assertThat(parcels.get(sent.parcelId()).getSpec().dispatch()).isNotNull();
    }

    @Test
    void returnRequiresCurrentVersionsMembershipCanonicalRequestAndCurrentAccess() {
        var created = create();
        var command = returnCommand(created);
        assertStatus(400, () -> service.removeCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.MoveCard("invalid", created.version(), "card-a", command.cardVersion())).block());
        assertStatus(400, () -> service.removeCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.MoveCard(command.requestId(), null, "card-a", command.cardVersion())).block());
        assertStatus(409, () -> service.removeCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.MoveCard(command.requestId(), 0L, "card-a", command.cardVersion())).block());
        assertStatus(409, () -> service.removeCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.MoveCard(command.requestId(), created.version(), "card-a", 0L)).block());
        assertStatus(409, () -> service.removeCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.MoveCard(command.requestId(), created.version(), "other-card", 1L)).block());
        var visitor = new Actor("visitor", false, false, false);
        assertStatus(403, () -> service.removeCard(visitor, INSTANCE, created.parcelId(), command).block());
        when(callsigns.requireAccessible(alice, "other-instance")).thenReturn(Mono.just(instance));
        assertStatus(404, () -> service.removeCard(alice, "other-instance", created.parcelId(), command).block());
        assertThat(parcels.get(created.parcelId()).getRemovals()).isEmpty();
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.MADE);
    }

    static java.util.stream.Stream<Arguments> interruptedReturnSteps() {
        return java.util.stream.IntStream.rangeClosed(1, 3).boxed().flatMap(step ->
            java.util.stream.Stream.of(Arguments.of(step, false), Arguments.of(step, true)));
    }

    @Test
    void removalAuditFailureKeepsCurrentMembershipLockedUntilDurableRecovery() {
        var created = create(); var command = returnCommand(created);
        when(audit.append(any())).thenAnswer(value -> {
            AuditEvent event = value.getArgument(0);
            return event.action().equals("REMOVE_CARD") ? Mono.error(new IllegalStateException("offline"))
                : Mono.fromRunnable(() -> events.putIfAbsent(event.id(), event));
        });
        assertStatus(503, () -> service.removeCard(alice, INSTANCE, created.parcelId(), command).block());
        assertThat(parcels.get(created.parcelId()).relatedCardIds()).containsExactly("card-a");
        assertThat(cardService().actions(alice, INSTANCE, "card-a").block().allowed()).isEmpty();
        assertStatus(409, () -> service.create(alice, INSTANCE, request()).block());
        successfulAudit();
        service.retryAudit(alice, INSTANCE, created.parcelId()).block();
        assertThat(parcels.get(created.parcelId()).relatedCardIds()).isEmpty();
        assertThat(cardService().actions(alice, INSTANCE, "card-a").block().allowed()).contains("PACK", "VOID").doesNotContain("EDIT", "RELEASE");
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.MADE);
    }

    @ParameterizedTest
    @MethodSource("interruptedReturnSteps")
    void eachRemovalWriteAndAuditRecoversOriginalFactsWithoutWritingCard(int failureStep, boolean afterCommit) {
        var created = create(); var command = returnCommand(created); var original = copy(card, Card.class);
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        var failOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(client.update(any(Parcel.class))).thenAnswer(value -> Mono.fromSupplier(() -> {
            Parcel changed = value.getArgument(0);
            return injected(counter, failOnce, failureStep, afterCommit, () -> persist(changed, changed.getMetadata().getVersion() + 1));
        }));
        when(audit.append(any())).thenAnswer(value -> Mono.fromRunnable(() -> {
            AuditEvent event = value.getArgument(0);
            injected(counter, failOnce, failureStep, afterCommit, () -> { events.putIfAbsent(event.id(), event); return event; });
        }));
        assertStatus(503, () -> service.removeCard(alice, INSTANCE, created.parcelId(), command).block());
        var saved = parcels.get(created.parcelId()).getRemovals();
        var restarted = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance()); restarted.indexesReady();
        var recoveredService = new ParcelService(client, callsigns, restarted, audit, new CardPacking(client), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
        var recovered = recoveredService.removeCard(alice, INSTANCE, created.parcelId(), command).block();
        assertThat(recovered.terminated()).isTrue(); assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.removals()).hasSize(1);
        if (!saved.isEmpty()) { assertThat(recovered.removals()).isEqualTo(saved); }
        assertThat(card.getSpec()).isEqualTo(original.getSpec());
        assertThat(card.getProduction()).isEqualTo(original.getProduction());
        assertThat(card.getMetadata().getVersion()).isEqualTo(original.getMetadata().getVersion());
        assertThat(events.values().stream().filter(event -> event.action().equals("REMOVE_CARD"))).hasSize(1);
        assertThat(recoveredService.removeCard(alice, INSTANCE, created.parcelId(), command).block()).isEqualTo(recovered);
        verify(client, never()).update(any(Card.class));
    }

    private static <T> T injected(java.util.concurrent.atomic.AtomicInteger counter,
                                  java.util.concurrent.atomic.AtomicBoolean failOnce,
                                  int failureStep, boolean afterCommit, java.util.function.Supplier<T> operation) {
        boolean fail = counter.incrementAndGet() == failureStep && failOnce.compareAndSet(true, false);
        if (fail && !afterCommit) { throw new IllegalStateException("injected before commit"); }
        T result = operation.get();
        if (fail) { throw new IllegalStateException("injected after commit"); }
        return result;
    }

    @Test
    void confirmedPostalCardCanBeVoidedWithoutPretendingItWasReturnedOrRewritingReceipt() {
        var sent = dispatch(create());
        var access = access(sent.parcelId(), "ALL_RECEIVED");
        var receipt = service.confirm(access).block();
        var originalParcel = JsonUtils.objectToJson(parcels.get(sent.parcelId()));
        var snapshots = card.getSpec().qsoSnapshots();
        var cards = cardService();
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).contains("VOID").doesNotContain("RECALL_CARD");
        var command = new CardModels.VoidCard(card.getMetadata().getVersion(), "收卡人报告污损，另制实物补寄");
        var voided = cards.voidCard(alice, INSTANCE, "card-a", command).block();
        assertThat(voided.voiding().reason()).isEqualTo(command.reason());
        assertThat(voided.released()).isFalse();
        assertThat(voided.currentQsoIds()).isEmpty();
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertThat(JsonUtils.objectToJson(parcels.get(sent.parcelId()))).isEqualTo(originalParcel);
        assertThat(service.publicView(access).block()).isEqualTo(receipt);
        assertThat(service.confirm(access).block()).isEqualTo(receipt);
        assertThat(parcels.get(sent.parcelId()).getRecalls()).isEmpty();
        assertThat(cards.voidCard(alice, INSTANCE, "card-a", command).block().voiding()).isEqualTo(voided.voiding());
    }

    @Test
    void lateOldConfirmationDoesNotPreventVoidingAnAlreadyRecalledCard() {
        var sent = dispatch(create());
        var access = access(sent.parcelId(), "ALL_RECEIVED");
        var recalled = service.recallCard(alice, INSTANCE, sent.parcelId(), new ParcelModels.RecallCard(
            UUID.randomUUID().toString(), sent.version(), "card-a", card.getMetadata().getVersion(), null)).block();
        var receipt = service.confirm(access).block();
        var cards = cardService();
        var voided = cards.voidCard(alice, INSTANCE, "card-a", new CardModels.VoidCard(card.getMetadata().getVersion(), "已取回原卡损坏")).block();
        assertThat(voided.currentQsoIds()).isEmpty();
        assertThat(parcels.get(sent.parcelId()).getRecalls()).isEqualTo(recalled.recalls());
        assertThat(service.publicView(access).block()).isEqualTo(receipt);
        assertStatus(409, () -> service.cancelRecall(alice, INSTANCE, sent.parcelId(), new ParcelModels.CancelRecall(
            UUID.randomUUID().toString(), parcels.get(sent.parcelId()).getMetadata().getVersion(), recalled.recalls().getFirst().requestId(), "不能撤销已作废实物的取回")).block());
    }

    @Test
    void onlineHandoverCanFollowRemovalFromPendingParcelAndPreventsAnotherPacking() {
        eyeCard(EyeballExchange.Kind.ONLINE);
        assertThat(card.getHandover()).isNull(); // Previously saved online cards have no handover record.
        var cards = cardService();
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).contains("PACK", "CONFIRM_HANDOVER");
        var initial = create();
        assertStatus(409, () -> cards.recordHandover(alice, INSTANCE, "card-a", handover()).block());
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).doesNotContain("PACK", "CONFIRM_HANDOVER");
        var removed = service.removeCard(alice, INSTANCE, initial.parcelId(), returnCommand(initial)).block();
        var actual = cards.recordHandover(alice, INSTANCE, "card-a", handover()).block();
        assertThat(actual.handover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertThat(actual.type()).isEqualTo(Card.Type.EYEBALL_ONLINE);
        assertThat(actual.released()).isFalse();
        assertThat(CardDelivery.current(card, null)).isEqualTo(CardQuery.Delivery.HANDED_OVER);
        assertThat(service.forCard(alice, INSTANCE, "card-a").block().history()).singleElement()
            .satisfies(history -> assertThat(history.removals()).isEqualTo(removed.removals()));
        assertStatus(409, () -> new CardPacking(client)
            .requirePackable(INSTANCE, "card-a", actual.version(), "BG4ABC").block());
    }

    @Test
    void offlineCardCanBeMailedAndHandedOverOnlyAfterTheOriginalHasBeenTakenBack() {
        eyeCard(EyeballExchange.Kind.OFFLINE);
        var cards = cardService();
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).contains("PACK", "CONFIRM_HANDOVER");
        var sent = dispatch(create());
        assertStatus(409, () -> cards.recordHandover(alice, INSTANCE, "card-a", handover()).block());
        assertStatus(409, () -> create());
        var recalled = service.recallCard(alice, INSTANCE, sent.parcelId(), new ParcelModels.RecallCard(
            UUID.randomUUID().toString(), sent.version(), "card-a", card.getMetadata().getVersion(), null)).block();
        var lateReceipt = service.confirm(access(sent.parcelId(), "ALL_RECEIVED")).block();
        var actual = cards.recordHandover(alice, INSTANCE, "card-a", handover()).block();
        assertThat(actual.handover().status()).isEqualTo(Card.HandoverStatus.HANDED_OVER);
        assertThat(CardDelivery.current(card, CardQuery.Delivery.WAITING_RESEND)).isEqualTo(CardQuery.Delivery.HANDED_OVER);
        assertStatus(409, () -> service.cancelRecall(alice, INSTANCE, sent.parcelId(), new ParcelModels.CancelRecall(
            UUID.randomUUID().toString(), parcels.get(sent.parcelId()).getMetadata().getVersion(),
            recalled.recalls().getFirst().requestId(), "取消取回")).block());
        assertThat(service.publicView(access(sent.parcelId(), "ALL_RECEIVED")).block()).isEqualTo(lateReceipt);
        assertThat(parcels.get(sent.parcelId()).getRecalls()).isEqualTo(recalled.recalls());
    }

    @Test
    void legacyIndependentPostalReturnAllowsOnlineHandoverAndPreservesTheReturn() {
        eyeCard(EyeballExchange.Kind.ONLINE);
        card.setPostalDelivery(new Card.PostalDelivery(null, null, List.of()));
        var cards = cardService();
        assertThat(CardDelivery.current(card, null)).isEqualTo(CardQuery.Delivery.DISPATCHED);
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed())
            .contains("RECALL_POSTAL_DELIVERY").doesNotContain("PACK", "CONFIRM_HANDOVER");
        assertStatus(409, () -> cards.recordHandover(alice, INSTANCE, "card-a", handover()).block());
        var recall = new CardModels.RecallPostalDelivery(UUID.randomUUID().toString(), card.getMetadata().getVersion(), null);
        var returned = cards.recallPostalDelivery(alice, INSTANCE, "card-a", recall).block();
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed())
            .contains("PACK", "CONFIRM_HANDOVER", "CANCEL_POSTAL_RECALL");
        var handed = cards.recordHandover(alice, INSTANCE, "card-a", handover()).block();
        assertThat(handed.postalDelivery()).isEqualTo(returned.postalDelivery());
        assertThat(CardDelivery.current(card, null)).isEqualTo(CardQuery.Delivery.HANDED_OVER);
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed())
            .doesNotContain("PACK", "CONFIRM_HANDOVER", "CANCEL_POSTAL_RECALL");
        assertStatus(409, () -> cards.cancelPostalRecall(alice, INSTANCE, "card-a",
            new CardModels.CancelPostalRecall(UUID.randomUUID().toString(), handed.version(),
                recall.requestId(), "撤销原次取回")).block());
    }

    @Test
    void concurrentPackingAndHandoverCanCommitExactlyOneDeliveryPath() {
        eyeCard(EyeballExchange.Kind.ONLINE);
        var pack = service.create(alice, INSTANCE, request()).materialize().subscribeOn(Schedulers.parallel());
        var hand = cardService().recordHandover(alice, INSTANCE, "card-a", handover())
            .materialize().subscribeOn(Schedulers.parallel());
        var outcomes = Mono.zip(pack, hand).block();
        var packed = outcomes.getT1().isOnNext();
        assertThat(outcomes.getT2().isOnNext()).isNotEqualTo(packed);
        assertThat(packed ? outcomes.getT2().getThrowable() : outcomes.getT1().getThrowable())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        assertThat(parcels.values().stream().anyMatch(parcel -> parcel.relatedCardIds().contains("card-a"))).isEqualTo(packed);
        assertThat(CardDelivery.handedOver(card)).isNotEqualTo(packed);
    }

    private void eyeCard(EyeballExchange.Kind kind) {
        var spec = card.getSpec();
        card.setSpec(new Card.Spec(spec.callsignId(), spec.cardDesignId(), spec.designName(), List.of(),
            spec.stage(), spec.released(), spec.deleted(), spec.release(), spec.deletion(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
        var fields = new EyeballFields("BI1KBU/P", "BG4ABC/P", "2026-10-19", "12:34", "北京", null);
        var offline = kind == EyeballExchange.Kind.OFFLINE;
        card.setEyeball(new Card.EyeballSnapshot(null, fields, kind, offline ? "台聚" : null));
        if (offline) {
            card.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, "alice", ORIGINAL));
        }
    }

    private CardModels.ChangeHandover handover() {
        return new CardModels.ChangeHandover(card.getMetadata().getVersion(), Card.HandoverStatus.HANDED_OVER,
            "2026-10-22", "15:09");
    }

    private CardService cardService() {
        return new CardService(client, callsigns, mock(StockService.class), operations, audit,
            new CardImageService(client), qsoOperations, com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    }

    private void multiQsoCard() {
        var spec = card.getSpec();
        var first = spec.qsoSnapshots().getFirst();
        var second = new Card.QsoSnapshot("qso-b", first.activityId(), first.fields(), first.activityName());
        card.setSpec(new Card.Spec(spec.callsignId(), spec.cardDesignId(), spec.designName(),
            List.of(first, second), spec.stage(), spec.released(), spec.deleted(), spec.release(), spec.deletion(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
    }

    private ParcelModels.MoveCard returnCommand(ParcelModels.ParcelView parcel) {
        return new ParcelModels.MoveCard(UUID.randomUUID().toString(), parcel.version(), "card-a",
            card.getMetadata().getVersion());
    }

    private ParcelModels.ParcelView create() { return service.create(alice, INSTANCE, request()).block(); }
    private ParcelModels.ParcelView dispatch(ParcelModels.ParcelView parcel) {
        return service.dispatch(alice, INSTANCE, parcel.parcelId(),
            new ParcelModels.DispatchParcel(parcel.version(), "平信", null)).block();
    }
    private ParcelModels.PublicAccess access(String parcelId, String acknowledgement) {
        var group = parcels.get(parcelId).getSpec().groups().getFirst();
        return new ParcelModels.PublicAccess(parcelId, group.groupId(), group.token(), acknowledgement);
    }
    private static ParcelModels.CreateParcel request() {
        return new ParcelModels.CreateParcel(UUID.randomUUID().toString(), "card-a", 9L, "bg4abc",
            "接收人", "北京市海淀区", "本次寄送地址", null, null, null, null);
    }
    private void successfulAudit() {
        doAnswer(value -> Mono.fromRunnable(() -> {
            AuditEvent event = value.getArgument(0);
            events.putIfAbsent(event.id(), event);
        })).when(audit).append(any(AuditEvent.class));
    }
    private void successfulUpdates() {
        when(client.update(any(Parcel.class))).thenAnswer(value -> Mono.fromSupplier(() -> {
            Parcel changed = value.getArgument(0);
            Parcel stored = parcels.get(changed.getMetadata().getName());
            if (!stored.getMetadata().getVersion().equals(changed.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale version");
            }
            return persist(changed, stored.getMetadata().getVersion() + 1);
        }));
    }
    private Parcel persist(Parcel parcel, long version) {
        var stored = copy(parcel, Parcel.class);
        stored.getMetadata().setVersion(version);
        parcels.put(stored.getMetadata().getName(), stored);
        return copy(stored, Parcel.class);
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
