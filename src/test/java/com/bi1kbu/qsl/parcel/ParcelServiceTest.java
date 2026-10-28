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
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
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
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class ParcelServiceTest {
    private static final String INSTANCE = "instance-a";
    private static final Instant ORIGINAL = Instant.parse("2026-10-20T00:00:00Z");
    private final com.bi1kbu.qsl.qso.QsoOperations qsoOperations = new com.bi1kbu.qsl.qso.QsoOperations();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardOperations operations = new CardOperations();
    private final ParcelService service = new ParcelService(client, callsigns, operations, audit,
        new CardPacking(client));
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
        when(callsigns.requireAccessible(any(Actor.class), any(String.class))).thenReturn(
            Mono.error(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN, "无权访问此呼号实例")));
        when(callsigns.requireOperation(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireAuditRecovery(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireOperation(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(callsigns.requireManagement(any(Actor.class), any(String.class), any(PermissionNode.class)))
            .thenAnswer(call -> callsigns.requireAccessible(call.getArgument(0), call.getArgument(1)));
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
        card.setSpec(new Card.Spec(INSTANCE, "design-a", "batch-a", "卡款", List.of(
            new Card.QsoSnapshot("qso-a", "activity-a", new QsoFields(LocalDate.of(2026, 10, 19),
                "12:34", "BI1KBU/P", "BG4ABC/P", "FT8", "20m", new BigDecimal("14.074"),
                "北京", "OM89", "上海", "原卡私人地址", "PM01",
            null, null, null, null, null, null, null, null, null), null)), Card.Stage.MADE,
            false, false, null, null, "alice", ORIGINAL, "alice", ORIGINAL));
        card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, "alice", ORIGINAL));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(value ->
            "card-a".equals(value.getArgument(1)) ? Mono.just(copy(card, Card.class)) : Mono.empty());
        when(client.fetch(eq(Parcel.class), anyString())).thenAnswer(value -> Mono.defer(() -> {
            var parcel = parcels.get(value.getArgument(1));
            return parcel == null ? Mono.empty() : Mono.just(copy(parcel, Parcel.class));
        }));
        when(client.countBy(eq(Parcel.class), any(ListOptions.class))).thenAnswer(value ->
            Mono.fromSupplier(() -> parcels.values().stream()
                .filter(parcel -> parcel.getSpec().currentCardIds().contains("card-a")).count()));
        when(client.create(any(Parcel.class))).thenAnswer(value -> Mono.fromSupplier(() ->
            persist(value.getArgument(0), 1L)));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(value ->
            Flux.defer(() -> Flux.fromIterable(parcels.values().stream()
                .filter(parcel -> parcel.relatedCardIds().contains("card-a"))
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
    void createRetainsIndependentContactAndOnlyOneCurrentMembership() {
        var created = create();
        assertThat(created.recipient()).isEqualTo("接收人");
        assertThat(created.address()).isEqualTo("本次寄送地址");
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
            new ParcelModels.EditParcel(created.version(), "新收件人", "新地址", null, null, null, null)).block();
        assertThat(service.create(alice, INSTANCE, request).block()).isEqualTo(edited);
        assertStatus(409, () -> service.create(alice, INSTANCE, new ParcelModels.CreateParcel(
            request.requestId(), request.cardId(), 9L, "BG4ABC", "其他人", "本次寄送地址",
            null, null, null, null)).block());
        assertThat(parcels).hasSize(1);
    }

    @Test
    void staleCardAndParcelVersionsAreRejected() {
        var request = request();
        assertStatus(409, () -> service.create(alice, INSTANCE, new ParcelModels.CreateParcel(
            request.requestId(), "card-a", 8L, "BG4ABC", "接收人", "地址", null, null, null, null)).block());
        var created = create();
        assertStatus(409, () -> service.edit(alice, INSTANCE, created.parcelId(),
            new ParcelModels.EditParcel(0L, "人", "地址", null, null, null, null)).block());
        assertStatus(409, () -> service.dispatch(alice, INSTANCE, created.parcelId(),
            new ParcelModels.DispatchParcel(0L, "邮寄", null)).block());
        assertThat(parcels.get(created.parcelId()).getSpec().dispatch()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"creation", "productionMissing", "released", "deleted", "pending", "otherInstance"})
    void unusableCardCannotBePacked(String reason) {
        var spec = card.getSpec();
        card.setSpec(new Card.Spec(reason.equals("otherInstance") ? "other" : INSTANCE,
            spec.cardDesignId(), spec.batchId(), spec.designName(), spec.qsoSnapshots(),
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
            new ParcelModels.EditParcel(sent.version(), "人", "地址", null, null, null, null)).block());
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
    void credentialsAndCurrentInstanceBlockAreCheckedOnEveryAnonymousRequest() {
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
        assertStatus(404, () -> service.publicView(access).block());
        assertStatus(404, () -> service.confirm(access).block());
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
        assertStatus(400, () -> ParcelService.contact(null, "地址", null, null, null, null));
        assertStatus(400, () -> ParcelService.contact("人", "  ", null, null, null, null));
        assertThat(ParcelService.contact(" 人 ", " 地址 ", " ", null, null, null))
            .isEqualTo(new Parcel.Contact("人", "地址", null, null, null, null));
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
    void returnedSingleCardEndsParcelAndOldRequestNeverRunsAgainAfterReproduction() {
        var created = create();
        var originalProduction = card.getProduction();
        var command = returnCommand(created);
        var returned = service.returnCard(alice, INSTANCE, created.parcelId(), command).block();
        assertThat(returned.terminated()).isTrue();
        assertThat(returned.returnTask().completed()).isTrue();
        assertThat(returned.groups()).singleElement().satisfies(group -> {
            assertThat(group.cardIds()).isEmpty();
            assertThat(group.callsignId()).isEqualTo(INSTANCE);
        });
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.REWORK);
        assertThat(card.getSpec().currentQsoIds()).containsExactly("qso-a");
        assertThat(card.getSpec().released()).isFalse();
        assertThat(card.getReturnHistory()).singleElement()
            .satisfies(history -> assertThat(history.production()).isEqualTo(originalProduction));
        assertStatus(409, () -> service.dispatch(alice, INSTANCE, created.parcelId(),
            new ParcelModels.DispatchParcel(returned.version(), "平信", null)).block());
        assertStatus(409, () -> service.edit(alice, INSTANCE, created.parcelId(),
            new ParcelModels.EditParcel(returned.version(), "收件人", "地址", null, null, null, null)).block());
        var cards = cardService();
        var remade = cards.complete(alice, INSTANCE, "card-a",
            new CardModels.CompleteCard(card.getMetadata().getVersion(), Card.ProductionMethod.EXTERNAL_PRINT)).block();
        assertThat(service.returnCard(alice, INSTANCE, created.parcelId(), command).block()).isEqualTo(returned);
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.MADE);
        assertThat(card.getMetadata().getVersion()).isEqualTo(remade.version());
        assertThat(card.getReturnHistory()).hasSize(1);
        var repacked = service.create(alice, INSTANCE, new ParcelModels.CreateParcel(UUID.randomUUID().toString(),
            "card-a", remade.version(), "BG4ABC", "收件人", "地址", null, null, null, null)).block();
        assertThat(repacked.parcelId()).isNotEqualTo(created.parcelId());
        var second = service.returnCard(alice, INSTANCE, repacked.parcelId(), returnCommand(repacked)).block();
        assertThat(second.returnTask().completed()).isTrue();
        assertThat(card.getReturnHistory()).hasSize(2);
    }

    @Test
    void softDeletedMultiQsoCardKeepsAllAssociationsUntilReturnedAndReleased() {
        multiQsoCard();
        var snapshots = card.getSpec().qsoSnapshots();
        var created = create();
        var cards = cardService();
        var hidden = cards.softDelete(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(card.getMetadata().getVersion())).block();
        assertThat(hidden.currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        assertThat(hidden.qsoSnapshots()).hasSize(2);

        var returned = service.returnCard(alice, INSTANCE, created.parcelId(), returnCommand(created)).block();
        assertThat(returned.terminated()).isTrue();
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.REWORK);
        assertThat(card.getSpec().currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertThat(card.getSpec().deleted()).isTrue();
        var returnHistory = card.getReturnHistory();
        assertThat(returnHistory).hasSize(1);

        var creation = cards.returnToCreation(alice, INSTANCE, "card-a",
            new CardModels.ReturnCard(UUID.randomUUID().toString(), card.getMetadata().getVersion())).block();
        assertThat(creation.stage()).isEqualTo(Card.Stage.CREATION);
        assertThat(creation.currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertThat(card.getReturnHistory()).hasSize(2);

        var released = cards.release(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(creation.version())).block();
        assertThat(released.released()).isTrue();
        assertThat(released.deleted()).isTrue();
        assertThat(released.currentQsoIds()).isEmpty();
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertThat(card.getReturnHistory()).containsAll(returnHistory);
        assertThat(card.getReturnHistory()).hasSize(2);
        assertThat(released.deletion()).isEqualTo(hidden.deletion());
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
        assertStatus(409, () -> service.returnCard(alice, INSTANCE, sent.parcelId(),
            new ParcelModels.ReturnCard(UUID.randomUUID().toString(), sent.version(), "card-a", deleted.version())).block());
        assertStatus(409, () -> cards.returnToProduction(alice, INSTANCE, "card-a",
            new CardModels.ReturnCard(UUID.randomUUID().toString(), deleted.version())).block());
        assertStatus(409, () -> cards.returnToCreation(alice, INSTANCE, "card-a",
            new CardModels.ReturnCard(UUID.randomUUID().toString(), deleted.version())).block());
        assertStatus(409, () -> cards.release(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(deleted.version())).block());
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).containsExactly("EDIT_NOTE");
        var note = cards.editNote(alice, INSTANCE, "card-a",
            new CardModels.EditNote(deleted.version(), "交付后补充说明")).block();
        assertThat(note.text()).isEqualTo("交付后补充说明");
        assertThat(cards.note(alice, INSTANCE, "card-a").block()).isEqualTo(note);
        assertThat(card.getSpec()).isEqualTo(frozenSpec);
        assertThat(card.getProduction()).isEqualTo(frozenProduction);
        assertThat(parcels.get(sent.parcelId()).getSpec()).isEqualTo(frozenParcel);
        assertThat(card.getSpec().currentQsoIds()).containsExactlyInAnyOrder("qso-a", "qso-b");
        assertThat(card.getSpec().qsoSnapshots()).isEqualTo(snapshots);
        assertThat(card.getSpec().released()).isFalse();
        assertThat(parcels.get(sent.parcelId()).getSpec().currentCardIds()).containsExactly("card-a");
        assertThat(parcels.get(sent.parcelId()).getSpec().dispatch()).isNotNull();
    }

    @Test
    void returnRequiresCurrentVersionsMembershipCanonicalRequestAndCurrentAccess() {
        var created = create();
        var command = returnCommand(created);
        assertStatus(409, () -> service.resumeReturn(alice, INSTANCE, created.parcelId()).block());
        assertStatus(400, () -> service.returnCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.ReturnCard("invalid", created.version(), "card-a", command.cardVersion())).block());
        assertStatus(400, () -> service.returnCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.ReturnCard(command.requestId(), null, "card-a", command.cardVersion())).block());
        assertStatus(409, () -> service.returnCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.ReturnCard(command.requestId(), 0L, "card-a", command.cardVersion())).block());
        assertStatus(409, () -> service.returnCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.ReturnCard(command.requestId(), created.version(), "card-a", 0L)).block());
        assertStatus(409, () -> service.returnCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.ReturnCard(command.requestId(), created.version(), "other-card", 1L)).block());
        var visitor = new Actor("visitor", false, false, false);
        assertStatus(403, () -> service.returnCard(visitor, INSTANCE, created.parcelId(), command).block());
        assertStatus(403, () -> service.resumeReturn(visitor, INSTANCE, created.parcelId()).block());
        when(callsigns.requireAccessible(alice, "other-instance")).thenReturn(Mono.just(instance));
        assertStatus(404, () -> service.returnCard(alice, "other-instance", created.parcelId(), command).block());
        assertThat(parcels.get(created.parcelId()).getReturnTask()).isNull();
        assertThat(card.getSpec().stage()).isEqualTo(Card.Stage.MADE);
    }

    static java.util.stream.Stream<Arguments> interruptedReturnSteps() {
        return java.util.stream.IntStream.rangeClosed(1, 7).boxed().flatMap(step ->
            java.util.stream.Stream.of(Arguments.of(step, false), Arguments.of(step, true)));
    }

    @Test
    void independentAuditRetriesCannotUnlockReturnAndEveryBusinessWriterRechecksTheTask() {
        var creationRequest = request();
        var created = service.create(alice, INSTANCE, creationRequest).block();
        var command = returnCommand(created);
        when(audit.append(any())).thenAnswer(value -> {
            AuditEvent event = value.getArgument(0);
            return event.action().equals("RETURN_CARD") ? Mono.error(new IllegalStateException("offline"))
                : Mono.fromRunnable(() -> events.putIfAbsent(event.id(), event));
        });
        assertStatus(503, () -> service.returnCard(alice, INSTANCE, created.parcelId(), command).block());
        successfulAudit();
        service.retryAudit(alice, INSTANCE, created.parcelId()).block();
        var cards = cardService();
        cards.retryAudit(alice, INSTANCE, "card-a").block();
        assertThat(parcels.get(created.parcelId()).returnPending()).isTrue();
        assertThat(parcels.get(created.parcelId()).getSpec().currentCardIds()).isEmpty();
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().parcelId()).isEqualTo(created.parcelId());
        var version = card.getMetadata().getVersion();
        assertStatus(409, () -> cards.complete(alice, INSTANCE, "card-a",
            new CardModels.CompleteCard(version, Card.ProductionMethod.HANDWRITTEN)).block());
        assertStatus(409, () -> cards.edit(alice, INSTANCE, "card-a", new CardModels.EditCard(version,
            "2026-10-19", "12:34", "BI1KBU", "BG4ABC", "FT8", "20m", null,
            "北京", null, "上海", null, null,
            null, null, null, null, null, null, null, null, null)).block());
        assertStatus(409, () -> cards.returnToProduction(alice, INSTANCE, "card-a",
            new CardModels.ReturnCard(UUID.randomUUID().toString(), version)).block());
        assertStatus(409, () -> cards.returnToCreation(alice, INSTANCE, "card-a",
            new CardModels.ReturnCard(UUID.randomUUID().toString(), version)).block());
        assertStatus(409, () -> cards.release(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(version)).block());
        assertStatus(409, () -> cards.softDelete(alice, INSTANCE, "card-a",
            new CardModels.ChangeCard(version)).block());
        assertStatus(409, () -> service.create(alice, INSTANCE, creationRequest).block());
        assertStatus(409, () -> service.returnCard(alice, INSTANCE, created.parcelId(),
            new ParcelModels.ReturnCard(UUID.randomUUID().toString(), command.version(), "card-a", version)).block());
        var recovered = service.resumeReturn(alice, INSTANCE, created.parcelId()).block();
        assertThat(recovered.returnTask().completed()).isTrue();
        assertThat(cards.actions(alice, INSTANCE, "card-a").block().allowed()).contains("EDIT", "COMPLETE");
    }

    @ParameterizedTest
    @MethodSource("interruptedReturnSteps")
    void everyReturnWriteAndAuditCanResumeWithoutChangingOriginalFacts(int failureStep, boolean afterCommit) {
        var created = create();
        var command = returnCommand(created);
        var previousProduction = card.getProduction();
        var counter = new java.util.concurrent.atomic.AtomicInteger();
        var failOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
        when(client.update(any(Parcel.class))).thenAnswer(value -> Mono.fromSupplier(() -> {
            Parcel changed = value.getArgument(0);
            return injected(counter, failOnce, failureStep, afterCommit, () ->
                persist(changed, changed.getMetadata().getVersion() + 1));
        }));
        when(client.update(any(Card.class))).thenAnswer(value -> Mono.fromSupplier(() -> {
            Card changed = value.getArgument(0);
            return injected(counter, failOnce, failureStep, afterCommit, () -> {
                card = copy(changed, Card.class);
                card.getMetadata().setVersion(changed.getMetadata().getVersion() + 1);
                return copy(card, Card.class);
            });
        }));
        when(audit.append(any())).thenAnswer(value -> Mono.fromRunnable(() -> {
            AuditEvent event = value.getArgument(0);
            injected(counter, failOnce, failureStep, afterCommit, () -> {
                events.putIfAbsent(event.id(), event);
                return event;
            });
        }));
        assertStatus(503, () -> service.returnCard(alice, INSTANCE, created.parcelId(), command).block());
        var pending = service.status(alice, INSTANCE, created.parcelId()).block();
        // Summary GETs use direct fetches even while a write outcome has stopped indexed work.
        assertThat(cardService().status(alice, INSTANCE, "card-a").block()).isNotNull();
        var savedTask = parcels.get(created.parcelId()).getReturnTask();
        operations.indexesReady();
        if (savedTask != null && !savedTask.completed()) {
            assertThat(cardService().actions(alice, INSTANCE, "card-a").block().allowed())
                .containsExactly("RESUME_RETURN");
            assertStatus(409, () -> cardService().softDelete(alice, INSTANCE, "card-a",
                new CardModels.ChangeCard(card.getMetadata().getVersion())).block());
            assertStatus(409, () -> service.dispatch(alice, INSTANCE, created.parcelId(),
                new ParcelModels.DispatchParcel(pending.version(), "平信", null)).block());
        }
        // Fresh queue/service models a restart; storage and durable operation receipts survive it.
        var restarted = new CardOperations();
        restarted.indexesReady();
        var recoveredService = new ParcelService(client, callsigns, restarted, audit, new CardPacking(client));
        var bob = new Actor("bob", false, true, true);
        when(callsigns.requireAccessible(bob, INSTANCE)).thenAnswer(value -> Mono.just(instance));
        var recovered = recoveredService.returnCard(bob, INSTANCE, created.parcelId(), command).block();
        assertThat(recovered.returnTask().completed()).isTrue();
        assertThat(recovered.terminated()).isTrue();
        assertThat(recovered.auditPending()).isFalse();
        String expectedActor = savedTask == null ? "bob" : "alice";
        assertThat(recovered.returnTask().actor()).isEqualTo(expectedActor);
        if (savedTask != null) { assertThat(recovered.returnTask().at()).isEqualTo(savedTask.at()); }
        assertThat(card.getSpec().updatedBy()).isEqualTo(expectedActor);
        assertThat(card.getSpec().updatedAt()).isEqualTo(recovered.returnTask().at());
        assertThat(card.getReturnHistory()).singleElement().satisfies(history -> {
            assertThat(history.production()).isEqualTo(previousProduction);
            assertThat(history.actor()).isEqualTo(expectedActor);
            assertThat(history.at()).isEqualTo(recovered.returnTask().at());
        });
        assertThat(events.values().stream().filter(event -> event.action().equals("RETURN_CARD"))).hasSize(1);
        assertThat(events.values().stream().filter(event -> event.action().equals("RETURN_TO_PRODUCTION"))).hasSize(1);
        assertThat(recoveredService.resumeReturn(bob, INSTANCE, created.parcelId()).block()).isEqualTo(recovered);
        assertThat(card.getPendingAudit()).isNull();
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

    private CardService cardService() {
        return new CardService(client, callsigns, mock(StockService.class), operations, audit,
            new CardImageService(client), qsoOperations, com.bi1kbu.qsl.received.ReceivedTestSupport.readyOperations());
    }

    private void multiQsoCard() {
        var spec = card.getSpec();
        var first = spec.qsoSnapshots().getFirst();
        var second = new Card.QsoSnapshot("qso-b", first.activityId(), first.fields(), first.activityName());
        card.setSpec(new Card.Spec(spec.callsignId(), spec.cardDesignId(), spec.batchId(), spec.designName(),
            List.of(first, second), spec.stage(), spec.released(), spec.deleted(), spec.release(), spec.deletion(),
            spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt()));
    }

    private ParcelModels.ReturnCard returnCommand(ParcelModels.ParcelView parcel) {
        return new ParcelModels.ReturnCard(UUID.randomUUID().toString(), parcel.version(), "card-a",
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
            "接收人", "本次寄送地址", null, null, null, null);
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
