package com.bi1kbu.qsl.parcel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class ParcelMultiServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-28T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final CardOperations operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ParcelService service = new ParcelService(client, callsigns, operations, audit, new CardPacking(client), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Actor admin = new Actor("root", true, true, true);
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final Map<String, Card> cards = new HashMap<>();
    private final Map<String, Parcel> parcels = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private String failAuditScope;
    private Bureau bureau;

    @BeforeEach
    void storage() {
        operations.indexesReady();
        for (String scope : List.of("a", "b")) {
            var instance = new CallsignInstance(); instance.setMetadata(RequestIdentity.metadata(scope));
            instance.setSpec(new CallsignInstance.Spec("BI1" + scope.toUpperCase(), "alice", "activity", true, false,
                "alice", NOW, "alice", NOW, null, 0)); instances.put(scope, instance);
        }
        for (String id : List.of("a1", "a2", "a3", "a4", "b1", "b2")) { cards.put(id, card(id)); }
        var eye = cards.get("a2"); eye.setEyeball(new Card.EyeballSnapshot("exchange", new EyeballFields(
            "BI1A", "BG4X", "2026-10-28", "00:00", null, null)));
        when(callsigns.requireParcelAdministrator(any(Actor.class))).thenAnswer(call -> {
            Actor actor = call.getArgument(0); return actor.superuser() ? Mono.just(actor) : Mono.error(forbidden());
        });
        when(callsigns.requireCardAccessible(any(Actor.class), anyString())).thenAnswer(call -> {
            Actor actor = call.getArgument(0); String scope = call.getArgument(1);
            return instances.containsKey(scope) && (actor.superuser() || (actor.equals(alice) && scope.equals("a")))
                ? Mono.just(instances.get(scope)) : Mono.error(forbidden());
        });
        when(callsigns.requireCardContinuation(any(Actor.class), anyString())).thenAnswer(call ->
            callsigns.requireCardAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireCardManagement(any(Actor.class), anyString())).thenAnswer(call ->
            callsigns.requireCardAccessible(call.getArgument(0), call.getArgument(1)));
        when(callsigns.requireCardAuditRecovery(any(Actor.class), anyString())).thenAnswer(call ->
            callsigns.requireCardAccessible(call.getArgument(0), call.getArgument(1)));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(cards.get(call.getArgument(1))).map(value -> copy(value, Card.class)));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(instances.get(call.getArgument(1))));
        when(client.fetch(eq(Parcel.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(parcels.get(call.getArgument(1))).map(value -> copy(value, Parcel.class)));
        when(client.fetch(eq(Bureau.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(bureau).map(value -> copy(value, Bureau.class)));
        when(client.countBy(eq(Parcel.class), any(ListOptions.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            ListOptions query = call.getArgument(1);
            String id = cards.keySet().stream().filter(name -> query.equals(ListOptions.builder().andQuery(equal("relatedCardIds", name)).build()))
                .findFirst().orElseThrow(() -> new AssertionError("unexpected count"));
            return parcels.values().stream().filter(parcel -> parcel.relatedCardIds().contains(id)).count();
        }));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() -> {
            ListOptions query = call.getArgument(1);
            var result = new ArrayList<>(parcels.values());
            for (String scope : instances.keySet()) {
                if (query.equals(ListOptions.builder().andQuery(equal("callsignIds", scope)).build())) {
                    result.removeIf(parcel -> !parcel.callsignIds().contains(scope));
                }
            }
            for (String id : cards.keySet()) {
                if (query.equals(ListOptions.builder().andQuery(equal("relatedCardIds", id)).build())) {
                    result.removeIf(parcel -> !parcel.relatedCardIds().contains(id));
                }
                if (query.equals(ListOptions.builder().andQuery(equal("allCardIds", id)).build())) {
                    result.removeIf(parcel -> !parcel.allCardIds().contains(id));
                }
            }
            return Flux.fromIterable(result).map(value -> copy(value, Parcel.class));
        }));
        when(client.create(any(Parcel.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), 1L)));
        when(client.update(any(Parcel.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Parcel value = call.getArgument(0); var old = parcels.get(value.getMetadata().getName());
            if (!old.getMetadata().getVersion().equals(value.getMetadata().getVersion())) { throw new OptimisticLockingFailureException("stale"); }
            return persist(value, old.getMetadata().getVersion() + 1);
        }));
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Card value = call.getArgument(0); var old = cards.get(value.getMetadata().getName());
            if (!old.getMetadata().getVersion().equals(value.getMetadata().getVersion())) { throw new OptimisticLockingFailureException("stale card"); }
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1); cards.put(value.getMetadata().getName(), copy(value, Card.class));
            return copy(value, Card.class);
        }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent value = call.getArgument(0);
            if (value.callsignId().equals(failAuditScope)) { throw new IllegalStateException("audit unavailable"); }
            events.putIfAbsent(value.id(), value);
        }));
    }

    @Test
    void sameInstanceMixesQslAndOnlineEyeAndConfirmsOnlyItsGroupWithoutCardWrites() {
        var before = JsonUtils.objectToJson(cards);
        var created = service.create(alice, "a", command(group("a", "BG4X", "a@example.test", "a1", "a2"))).block();
        assertThat(created.groups()).singleElement().satisfies(group -> assertThat(group.cardIds()).containsExactly("a1", "a2"));
        assertThat(created.route()).isEqualTo("DIRECT");
        var sent = dispatch(alice, "a", created);
        var receipt = service.confirm(access(sent, sent.groups().getFirst().groupId())).block();
        assertThat(receipt.cards()).extracting(ParcelModels.PublicCard::type).containsExactly(Card.Type.QSL, Card.Type.EYEBALL_ONLINE);
        assertThat(JsonUtils.objectToJson(cards)).isEqualTo(before);
    }

    @Test
    void eyeballParcelFilterIncludesOfflineMixedHistoryBeforePagingAndRespectsSenderVisibility() {
        var card = cards.get("a2");
        card.setEyeball(new Card.EyeballSnapshot("exchange", card.getEyeball().fields(),
            EyeballExchange.Kind.OFFLINE, "台聚"));
        card.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, "alice", NOW));
        var parcel = mixed();
        service.create(alice, "a", command(group("a", "BG4X", null, "a3"))).block();
        when(client.listAll(eq(Card.class), eq(ListOptions.builder()
            .andQuery(in("metadata.name", Set.of("a1", "a2", "a3")))
            .andQuery(in("type", List.of("EYEBALL_ONLINE", "EYEBALL_OFFLINE"))).build()), eq(Sort.unsorted())))
            .thenReturn(Flux.just(card));
        var first = eyeballParcels(alice, "a", 1);
        assertThat(first.total()).isEqualTo(1);
        assertThat(first.items()).singleElement().satisfies(item -> {
            assertThat(item.parcelId()).isEqualTo(parcel.parcelId());
            assertThat(item.groups()).flatExtracting(ParcelModels.GroupView::cardIds).containsExactly("a1", "a2");
        });
        assertThat(eyeballParcels(alice, "a", 2).items()).isEmpty();
        when(client.listAll(eq(Card.class), eq(ListOptions.builder()
            .andQuery(in("metadata.name", Set.of("b1")))
            .andQuery(in("type", List.of("EYEBALL_ONLINE", "EYEBALL_OFFLINE"))).build()), eq(Sort.unsorted())))
            .thenReturn(Flux.empty());
        assertThat(eyeballParcels(admin, "b", 1).total()).isZero();
        var removed = service.removeCard(admin, null, parcel.parcelId(), new ParcelModels.MoveCard(
            UUID.randomUUID().toString(), parcel.version(), "a2", card.getMetadata().getVersion())).block();
        assertThat(removed.groups()).flatExtracting(ParcelModels.GroupView::cardIds).doesNotContain("a2");
        assertThat(eyeballParcels(alice, "a", 1).items()).extracting(ParcelModels.ParcelSummary::parcelId)
            .containsExactly(parcel.parcelId());
    }

    private ParcelModels.Parcels eyeballParcels(Actor actor, String scope, int page) {
        return service.list(actor, scope, page, 1, null, null, null, null, null, null, null,
            null, false, null, true).block();
    }

    @Test
    void printListAndEnvelopeOnlyShowActiveRecipientsOfTheChosenInstance() {
        var printing = new PrintParcelService(client, callsigns, operations, audit);
        var parcel = mixed();
        var before = JsonUtils.objectToJson(parcels);
        events.clear();
        var page = printing.list(alice, "a", " bg4y/mm ", "DIRECT", 1, 1).block();
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items().getFirst().recipientCallsigns()).containsExactly("BG4X", "BG4Y");
        assertThat(JsonUtils.objectToJson(page)).doesNotContain("address", "phone", "email", "groupId", "token");
        assertThat(printing.list(admin, "b", "BG4Y", null, 1, 20).block().total()).isZero();
        assertThat(printing.list(admin, "b", parcel.parcelId(), null, 1, 20).block().total()).isEqualTo(1);
        assertThat(printing.list(admin, "b", null, null, 2, 1).block().items()).isEmpty();
        assertThat(events).isEmpty();

        var envelope = printing.get(admin, "b", parcel.parcelId()).block();
        assertThat(envelope.parcel().recipientCallsigns()).containsExactly("BG4X");
        assertThat(envelope.addressLine1()).isNull();
        assertThat(envelope.addressLine2()).isEqualTo("共同实际地址");
        var json = JsonUtils.objectToJson(envelope);
        assertThat(json).contains(parcel.parcelId(), "parcelId", "共同收件人", "addressLine1", "addressLine2")
            .doesNotContain("\"address\"")
            .doesNotContain("BG4Y", "groupId", "email", "@example.test", "token", "cardIds", "createdBy");
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.callsignId()).isEqualTo("b");
            assertThat(event.actor()).isEqualTo(admin.username());
            assertThat(event.action()).isEqualTo("READ_CONTACT");
            assertThat(event.objectId()).isEqualTo(parcel.parcelId());
        });
        assertThat(JsonUtils.objectToJson(parcels)).isEqualTo(before);
    }

    @Test
    void envelopeBatchRespectsSelectionOrderAndUsesParcelSnapshotEvenAfterBureauChanges() {
        var printing = new PrintParcelService(client, callsigns, operations, audit);
        var first = mixed();
        bureau = new Bureau();
        bureau.setMetadata(RequestIdentity.metadata("bureau"));
        bureau.getMetadata().setVersion(4L);
        bureau.setSpec(new Bureau.Spec("原中转局", "中国", "名录收件人", "名录区", "名录地址", null, "地区", null, null,
            null, NOW, true, false, "root", NOW, "root", NOW));
        var second = service.create(alice, "a", new ParcelModels.CreateParcel(UUID.randomUUID().toString(),
            Parcel.Route.BUREAU, "bureau", 4L, "收件人", "本次中转区", "本次中转地址", "010000", "中国", "010 1234",
            List.of(group("a", "BG4X", "a@example.test", "a3")))).block();
        bureau = null;
        events.clear();

        var page = printing.list(alice, "a", null, "BUREAU", 1, 1).block();
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items().getFirst().parcelId()).isEqualTo(second.parcelId());
        var ids = List.of(second.parcelId(), first.parcelId());
        var batch = printing.envelopes(alice, "a", ids).block();
        assertThat(batch.items()).extracting(item -> item.parcel().parcelId()).containsExactlyElementsOf(ids);
        var envelope = batch.items().getFirst();
        assertThat(envelope.parcel().bureauName()).isEqualTo("原中转局");
        assertThat(envelope.addressLine1()).isEqualTo("本次中转区");
        assertThat(envelope.addressLine2()).isEqualTo("本次中转地址");
        assertThat(envelope.postalCode()).isEqualTo("010000");
        assertThat(envelope.country()).isEqualTo("中国");
        assertThat(envelope.phone()).isEqualTo("010 1234");
        assertThat(events.values()).extracting(AuditEvent::objectId).containsExactlyElementsOf(ids);
        assertThat(batch.items()).containsExactly(printing.get(alice, "a", second.parcelId()).block(),
            printing.get(alice, "a", first.parcelId()).block());
        status(400, () -> printing.list(alice, "a", null, "AIR", 1, 20).block());
        status(400, () -> printing.list(alice, "a", "a".repeat(254), null, 1, 20).block());
    }

    @Test
    void envelopeReadsRejectNoAccessEmptyMembershipTerminatedParcelsAndCompletedShipments() {
        var printing = new PrintParcelService(client, callsigns, operations, audit);
        var mixed = mixed();
        var id = mixed.parcelId();
        status(403, () -> printing.list(alice, "b", null, null, 1, 20).block());
        status(403, () -> printing.get(alice, "b", id).block());
        status(403, () -> printing.envelopes(alice, "b", List.of(id)).block());
        var reduced = service.removeCard(admin, null, id, returning(mixed, "b1")).block();
        assertThat(printing.list(admin, "b", null, null, 1, 20).block().total()).isZero();
        status(404, () -> printing.get(admin, "b", id).block());
        assertThat(printing.get(alice, "a", id).block().parcel().version()).isEqualTo(reduced.version());

        var empty = service.create(alice, "a", command(group("a", "BG4X", null, "a3"))).block();
        service.removeCard(alice, "a", empty.parcelId(), returning(empty, "a3")).block();
        status(404, () -> printing.get(alice, "a", empty.parcelId()).block());
        status(404, () -> printing.envelopes(alice, "a", List.of(id, empty.parcelId())).block());
        dispatch(admin, null, reduced);
        assertThat(printing.list(alice, "a", null, null, 1, 20).block().total()).isZero();
        status(404, () -> printing.get(alice, "a", id).block());
    }

    @Test
    void envelopeShowsPendingBusinessAuditButReadAuditFailureWithholdsContents() {
        var printing = new PrintParcelService(client, callsigns, operations, audit);
        failAuditScope = "b";
        status(503, this::mixed);
        var id = parcels.keySet().iterator().next();
        assertThat(printing.get(alice, "a", id).block().parcel().auditPending()).isTrue();
        failAuditScope = "a";
        assertThat(printing.list(alice, "a", null, null, 1, 20).block().items().getFirst().auditPending()).isTrue();
        status(503, () -> printing.get(alice, "a", id).block());
        status(503, () -> printing.envelopes(alice, "a", List.of(id)).block());
    }

    @Test
    void threeMixedGroupsHaveSeparateReceiptsAndScopedProjectionsNeverExposeOtherCardsOrEmails() {
        var created = mixed();
        var own = service.get(alice, "a", created.parcelId()).block();
        assertThat(own.groups()).hasSize(2).allSatisfy(group -> assertThat(group.callsignId()).isEqualTo("a"));
        assertThat(own.addressLine2()).isEqualTo("共同实际地址");
        assertThat(own.partial()).isTrue(); assertThat(own.canManage()).isFalse();
        assertThat(own.groups()).flatExtracting(ParcelModels.GroupView::cardIds).containsExactly("a1", "a2");
        assertThat(own.groups()).extracting(ParcelModels.GroupView::email).doesNotContain("b@example.test");
        var listing = service.list(alice, "a", 1, 20).block();
        assertThat(listing.items().getFirst().groups()).allSatisfy(group -> assertThat(group.email()).isNull());
        status(403, () -> service.dispatch(alice, "a", created.parcelId(), new ParcelModels.DispatchParcel(created.version(), "邮政", null)).block());
        var sent = dispatch(admin, null, created);
        var ownX = sent.groups().stream().filter(group -> group.callsignId().equals("a") && group.recipientCallsign().equals("BG4X")).findFirst().orElseThrow();
        service.confirm(access(sent, ownX.groupId())).block();
        var current = service.status(admin, null, sent.parcelId()).block();
        assertThat(current.groups()).filteredOn(group -> group.receipt() != null).extracting(ParcelModels.GroupView::groupId).containsExactly(ownX.groupId());
        assertThat(service.list(admin, null, 1, 20, null, null, null, true, "PARTIAL", null, null, null, false).block().total()).isEqualTo(1);
    }

    @Test
    void recipientSearchOnlyMatchesVisibleGroupsAndCombinesWithExactRecipientBeforePaging() {
        var parcel = mixed(); // Only instance a has BG4Y in this mixed parcel.
        var page = service.list(alice, "a", 1, 1, null, " bg4y/mm ", null, null, null, null, null, "bg4y/p", false).block();
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items()).extracting(ParcelModels.ParcelSummary::parcelId).containsExactly(parcel.parcelId());
        assertThat(service.list(alice, "a", 2, 1, null, null, null, null, null, null, null, "g4y", false)
            .block().items()).isEmpty();
        assertThat(service.list(admin, "b", 1, 10, null, null, null, null, null, null, null, "g4y", false)
            .block().total()).isZero();
        assertThat(service.list(admin, null, 1, 10, "b", null, null, null, null, null, null, "g4y", false)
            .block().total()).isZero();
        assertThat(service.list(admin, null, 1, 10, null, "BG4X", null, null, null, null, null, "g4y", false)
            .block().total()).isZero();
        assertThat(service.list(admin, null, 1, 10, null, null, null, null, null, null, null, " ", false)
            .block().total()).isEqualTo(1);
        status(400, () -> service.list(alice, "a", 1, 10, null, null, null, null, null, null, null,
            "a".repeat(254), false).block());
    }

    @Test
    void havingBothInstanceGrantsStillDoesNotPermitMixedWholeParcelOperations() {
        when(callsigns.requireCardAccessible(alice, "b")).thenReturn(Mono.just(instances.get("b")));
        status(403, () -> service.create(alice, null, command(group("a", "BG4X", null, "a1"), group("b", "BG4X", null, "b1"))).block());
        status(403, () -> service.create(alice, "a", command(group("a", "BG4X", null, "a1"), group("b", "BG4X", null, "b1"))).block());
        var created = mixed();
        status(403, () -> service.removeCard(alice, "a", created.parcelId(), returning(created, "a1")).block());
        assertThat(cards.get("a1").getSpec().stage()).isEqualTo(Card.Stage.MADE);
    }

    @Test
    void separateAuditFailurePausesTheWholeParcelAndRetryRetainsEachOriginalEvent() {
        failAuditScope = "b";
        status(503, this::mixed);
        var stored = parcels.values().iterator().next();
        assertThat(stored.getPendingAudits()).hasSize(2);
        var original = copy(stored, Parcel.class).getPendingAudits();
        assertThat(events.values()).filteredOn(event -> event.action().equals("CREATE")).hasSize(1);
        original.forEach(event -> {
            if (event.callsignId().equals("a")) { assertThat(event.changes()).extracting(AuditEvent.Change::after).doesNotContain("b1", "b@example.test"); }
            else { assertThat(event.changes()).extracting(AuditEvent.Change::after).doesNotContain("a1", "a2", "a@example.test"); }
        });
        status(409, () -> service.dispatch(admin, null, stored.getMetadata().getName(), new ParcelModels.DispatchParcel(stored.getMetadata().getVersion(), "邮政", null)).block());
        failAuditScope = null;
        service.retryAudit(admin, null, stored.getMetadata().getName()).block();
        assertThat(parcels.get(stored.getMetadata().getName()).auditPending()).isFalse();
        assertThat(events.values()).containsAll(original);
        assertThat(events.values()).filteredOn(event -> event.action().equals("CREATE")).hasSize(2);
    }

    @Test
    void bCannotAcknowledgeOrClearThePendingConfirmationOfA() {
        var sent = dispatch(admin, null, mixed());
        var groupA = sent.groups().stream().filter(group -> group.callsignId().equals("a")).findFirst().orElseThrow();
        var groupB = sent.groups().stream().filter(group -> group.callsignId().equals("b")).findFirst().orElseThrow();
        failAuditScope = "a";
        status(503, () -> service.confirm(access(sent, groupA.groupId())).block());
        var pending = parcels.get(sent.parcelId()).getPendingAudit();
        failAuditScope = null;
        status(404, () -> service.confirm(access(sent, groupB.groupId())).block());
        assertThat(parcels.get(sent.parcelId()).getPendingAudit()).isEqualTo(pending);
        var originalAt = parcels.get(sent.parcelId()).getSpec().groups().stream().filter(group -> group.groupId().equals(groupA.groupId())).findFirst().orElseThrow().receipt().at();
        assertThat(service.confirm(access(sent, groupA.groupId())).block().confirmedAt()).isEqualTo(originalAt);
        assertThat(events.values()).contains(pending);
    }

    @Test
    void consecutiveSingleCardReturnsPreserveTheRestAndNeverReplayAnEarlierCycle() {
        var created = service.create(alice, "a", command(group("a", "BG4X", null, "a1", "a2", "a3"))).block();
        var first = returning(created, "a1");
        var one = service.removeCard(alice, "a", created.parcelId(), first).block();
        assertThat(one.terminated()).isFalse();
        assertThat(one.groups().getFirst().cardIds()).containsExactly("a2", "a3");
        var two = service.removeCard(alice, "a", created.parcelId(), returning(one, "a2")).block();
        assertThat(two.groups().getFirst().cardIds()).containsExactly("a3");
        long unchanged = two.version();
        var replay = service.removeCard(alice, "a", created.parcelId(), first).block();
        assertThat(replay.version()).isEqualTo(unchanged);
        assertThat(replay.groups().getFirst().cardIds()).containsExactly("a3");
        assertThat(parcels.get(created.parcelId()).getRemovals()).extracting(Parcel.Removal::requestId).contains(first.requestId());
        assertThat(cards.get("a3").getSpec().stage()).isEqualTo(Card.Stage.MADE);
        assertThat(events.values()).filteredOn(event -> event.action().equals("REMOVE_CARD"))
            .allSatisfy(event -> assertThat(event.changes()).contains(new AuditEvent.Change("terminated", "false", "false")));
    }

    @Test
    void additionReusesOnlyLiveGroupsAndOldEmptyGroupNeverRevives() {
        qslCall("a3", "BG4Y"); qslCall("a4", "BG4Z");
        var created = service.create(alice, "a", command(group("a", "BG4X", null, "a1"), group("a", "BG4Y", null, "a3"))).block();
        String emptyId = created.groups().getFirst().groupId();
        var returned = service.removeCard(alice, "a", created.parcelId(), returning(created, "a1")).block();
        var add = new ParcelModels.AddCards(UUID.randomUUID().toString(), returned.version(), List.of(group("a", "BG4X", null, "a2")));
        var next = service.addCards(alice, "a", created.parcelId(), add).block();
        assertThat(next.groups()).hasSize(3);
        assertThat(next.groups()).filteredOn(group -> group.groupId().equals(emptyId)).singleElement().satisfies(group -> assertThat(group.active()).isFalse());
        assertThat(next.groups()).filteredOn(group -> group.recipientCallsign().equals("BG4X") && group.active()).singleElement()
            .satisfies(group -> assertThat(group.groupId()).isNotEqualTo(emptyId));
        assertThat(service.addCards(alice, "a", created.parcelId(), add).block().version()).isEqualTo(next.version());
        var sent = dispatch(alice, "a", next);
        status(404, () -> service.publicView(access(sent, emptyId)).block());
        status(409, () -> service.addCards(alice, "a", created.parcelId(), new ParcelModels.AddCards(UUID.randomUUID().toString(), sent.version(), List.of(group("a", "BG4Z", null, "a4")))).block());
    }

    @Test
    void addingToLiveGroupChecksExplicitEmailAndRequestIdentityWithoutMutatingTheCard() {
        var created = service.create(alice, "a", command(group("a", "BG4X", "first@example.test", "a1"))).block();
        status(409, () -> service.addCards(alice, "a", created.parcelId(), new ParcelModels.AddCards(UUID.randomUUID().toString(), created.version(), List.of(group("a", "BG4X", "other@example.test", "a2")))).block());
        var add = new ParcelModels.AddCards(UUID.randomUUID().toString(), created.version(), List.of(group("a", "BG4X", "first@example.test", "a2")));
        var next = service.addCards(alice, "a", created.parcelId(), add).block();
        assertThat(next.groups()).singleElement().satisfies(group -> assertThat(group.cardIds()).containsExactly("a1", "a2"));
        assertThat(cards.get("a2").getMetadata().getVersion()).isEqualTo(1L);
        status(409, () -> service.addCards(alice, "a", created.parcelId(), new ParcelModels.AddCards(add.requestId(), add.version(), List.of(group("a", "BG4X", "first@example.test", "a3")))).block());
    }

    @Test
    void bureauSnapshotCanBeCorrectedAfterDirectoryChangesWithoutRewritingTheDirectory() {
        eyeCall("a2", "BG4Y");
        bureau = new Bureau(); bureau.setMetadata(RequestIdentity.metadata("bureau")); bureau.getMetadata().setVersion(4L);
        bureau.setSpec(new Bureau.Spec("正式中转局", "中国", "名录收件人", "名录区", "名录地址", null, "地区", null, null, null,
            NOW, true, false, "root", NOW, "root", NOW));
        var input = new ParcelModels.CreateParcel(UUID.randomUUID().toString(), Parcel.Route.BUREAU, "bureau", 4L,
            "本次收件人", "本次中转区", "本次中转地址", null, "中国", null, List.of(group("a", "BG4X", null, "a1"), group("a", "BG4Y", null, "a2")));
        var created = service.create(alice, "a", input).block();
        var s = bureau.getSpec(); bureau.setSpec(new Bureau.Spec("改后名录", s.country(), s.recipient(), null, "另一地址", null,
            s.serviceArea(), null, null, null, NOW, false, false, "root", NOW, "root", NOW)); bureau.getMetadata().setVersion(5L);
        var before = JsonUtils.objectToJson(bureau);
        var edited = service.edit(alice, "a", created.parcelId(), new ParcelModels.EditParcel(created.version(), Parcel.Route.BUREAU,
            "bureau", 4L, "修正本次收件人", "修正本次区", "修正本次地址", null, null, null, List.of())).block();
        assertThat(edited.bureauName()).isEqualTo("正式中转局"); assertThat(edited.bureauVersion()).isEqualTo(4L);
        var envelope = new PrintParcelService(client, callsigns, operations, audit)
            .get(alice, "a", created.parcelId()).block();
        assertThat(edited.addressLine1()).isEqualTo("修正本次区");
        assertThat(edited.addressLine2()).isEqualTo("修正本次地址");
        assertThat(envelope.addressLine1()).isEqualTo(edited.addressLine1());
        assertThat(envelope.addressLine2()).isEqualTo(edited.addressLine2());
        assertThat(JsonUtils.objectToJson(bureau)).isEqualTo(before);
        status(409, () -> service.create(alice, "a", new ParcelModels.CreateParcel(UUID.randomUUID().toString(), Parcel.Route.BUREAU,
            "bureau", 5L, "人", null, "地址", null, null, null, List.of(group("a", "BG4X", null, "a3")))).block());
    }

    @Test
    void currentDeliveryIsResolvedFromEachGroupsOwnInstanceRatherThanFirstGroup() {
        var created = mixed();
        var relations = new ParcelCardRelations(client);
        assertThat(relations.forCard("b", "b1").block().parcelId()).isEqualTo(created.parcelId());
        assertThat(relations.deliveries("b").block()).containsOnlyKeys("b1");
        assertThat(relations.deliveries("a").block()).containsOnlyKeys("a1", "a2");
    }

    @Test
    void anEarlierAdditionCannotAcknowledgeAnotherPendingAdditionWithTheSameAction() {
        var created = service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block();
        var first = new ParcelModels.AddCards(UUID.randomUUID().toString(), created.version(), List.of(group("a", "BG4X", null, "a2")));
        var added = service.addCards(alice, "a", created.parcelId(), first).block();
        var second = new ParcelModels.AddCards(UUID.randomUUID().toString(), added.version(), List.of(group("a", "BG4X", null, "a3")));
        failAuditScope = "a";
        status(503, () -> service.addCards(alice, "a", created.parcelId(), second).block());
        var pending = parcels.get(created.parcelId()).getPendingAudit();
        failAuditScope = null;
        status(409, () -> service.addCards(alice, "a", created.parcelId(), first).block());
        assertThat(parcels.get(created.parcelId()).getPendingAudit()).isEqualTo(pending);
        var recovered = service.addCards(alice, "a", created.parcelId(), second).block();
        assertThat(recovered.groups().getFirst().cardIds()).containsExactly("a1", "a2", "a3");
        assertThat(events.values()).contains(pending);
    }

    @Test
    void aPublishedSingleParcelKeepsItsOldMailTokenAndDispatchThroughNewReadAndConfirmation() {
        var old = new Parcel(); old.setMetadata(RequestIdentity.metadata("legacy-parcel")); old.getMetadata().setVersion(5L);
        String token = "L".repeat(43);
        old.setSpec(new Parcel.Spec(new Parcel.Contact("旧收件人", null, "旧地址", null, null, null, "legacy@example.test"), "old-digest",
            List.of(new Parcel.ConfirmationGroup("legacy-group", "a", "BI1A", "BG4X", List.of("a1"), token, null)),
            new Parcel.Dispatch("旧投递", null, "original-actor", NOW), "original-actor", NOW, "original-actor", NOW));
        parcels.put("legacy-parcel", copy(old, Parcel.class));
        var read = service.get(alice, "a", "legacy-parcel").block();
        assertThat(read.route()).isEqualTo("DIRECT"); assertThat(read.groups().getFirst().email()).isEqualTo("legacy@example.test");
        assertThat(read.dispatch()).isEqualTo(old.getSpec().dispatch());
        var access = new ParcelModels.PublicAccess("legacy-parcel", "legacy-group", token, "ALL_RECEIVED");
        var confirmed = service.confirm(access).block();
        assertThat(service.confirm(access).block().confirmedAt()).isEqualTo(confirmed.confirmedAt());
        var stored = parcels.get("legacy-parcel");
        assertThat(stored.getSpec().groups().getFirst().token()).isEqualTo(token);
        assertThat(stored.getSpec().dispatch()).isEqualTo(old.getSpec().dispatch());
        assertThat(stored.getRoute()).isNull();
        assertThat(events.values()).filteredOn(event -> event.action().equals("CONFIRM_RECEIPT")).hasSize(1);
    }

    @Test
    void aRemovedCardKeepsItsFirstMainRecipientButCannotChooseAnotherEvenInANewParcel() {
        qslCall("a1", "JA1/BG4X/P");
        assertThat(service.forCard(alice, "a", "a1").block().recipientCallsign()).isNull();
        var created = service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block();
        service.removeCard(alice, "a", created.parcelId(), returning(created, "a1")).block();
        long version = cards.get("a1").getMetadata().getVersion();
        status(409, () -> service.create(alice, "a", command(group("a", "BG4Y", null, "a1"))).block());
        var same = service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block();
        assertThat(same.parcelId()).isNotEqualTo(created.parcelId());
        assertThat(same.groups().getFirst().recipientCallsign()).isEqualTo("BG4X");
        assertThat(cards.get("a1").getMetadata().getVersion()).isEqualTo(version);
    }

    @Test
    void aPublishedReturnedSingleCardKeepsTheOriginalGroupEvenWhenTheSnapshotNowHasAKnownSubject() {
        qslCall("a1", "JA1/BG4X/P", "BG4X");
        var old = new Parcel(); old.setMetadata(RequestIdentity.metadata("legacy-returned")); old.getMetadata().setVersion(5L);
        old.setSpec(new Parcel.Spec(new Parcel.Contact("旧人", null, "旧地址", null, null, null, null), "old", List.of(
            new Parcel.ConfirmationGroup("legacy-group", "a", "BI1A", "BG4Y", List.of(), "L".repeat(43), null)),
            null, "old", NOW, "old", NOW));
        old.setAssignments(List.of(new Parcel.Assignment("a1", "legacy-group")));
        parcels.put("legacy-returned", copy(old, Parcel.class));
        assertThat(service.forCard(alice, "a", "a1").block().recipientCallsign()).isEqualTo("BG4Y");
        status(409, () -> service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block());
        assertThat(service.create(alice, "a", command(group("a", "BG4Y", null, "a1"))).block().groups().getFirst().cardIds()).containsExactly("a1");
    }

    @Test
    void extendingALegacySingleParcelMaterializesItsMailBeforeAddingAnotherInstance() {
        String originalMail = "legacy-a@example.test";
        var old = new Parcel(); old.setMetadata(RequestIdentity.metadata("legacy-expansion")); old.getMetadata().setVersion(5L);
        old.setSpec(new Parcel.Spec(new Parcel.Contact("旧共用收件人", null, "旧共用地址", null, null, null, originalMail), "old",
            List.of(new Parcel.ConfirmationGroup("old-a-group", "a", "BI1A", "BG4X", List.of("a1"), "L".repeat(43), null)),
            null, "old", NOW, "old", NOW));
        parcels.put("legacy-expansion", copy(old, Parcel.class));
        assertThat(service.get(alice, "a", "legacy-expansion").block().groups().getFirst().email()).isEqualTo(originalMail);
        var appended = service.addCards(admin, null, "legacy-expansion", new ParcelModels.AddCards(UUID.randomUUID().toString(), 5L,
            List.of(group("b", "BG4X", "chosen-b@example.test", "b1")))).block();
        var ownA = service.get(alice, "a", appended.parcelId()).block();
        assertThat(ownA.groups()).singleElement().satisfies(group -> {
            assertThat(group.groupId()).isEqualTo("old-a-group"); assertThat(group.email()).isEqualTo(originalMail);
        });
        var ownB = service.get(admin, "b", appended.parcelId()).block();
        assertThat(ownB.email()).isNull();
        assertThat(ownB.groups()).singleElement().satisfies(group -> assertThat(group.email()).isEqualTo("chosen-b@example.test"));
        assertThat(JsonUtils.objectToJson(ownB)).doesNotContain(originalMail);
        var stored = parcels.get(appended.parcelId());
        assertThat(stored.getSpec().contact().email()).isNull();
        assertThat(stored.getGroupContacts()).hasSize(2);
        assertThat(stored.getSpec().groups().getFirst().token()).isEqualTo("L".repeat(43));
        assertThat(events.values()).filteredOn(event -> event.action().equals("ADD_CARDS") && event.callsignId().equals("a"))
            .singleElement().satisfies(event -> assertThat(event.changes()).contains(
                new AuditEvent.Change("contact.email", originalMail, null),
                new AuditEvent.Change("groups.old-a-group.email", null, originalMail)));
        assertThat(events.values()).filteredOn(event -> event.action().equals("ADD_CARDS") && event.callsignId().equals("b"))
            .allSatisfy(event -> assertThat(JsonUtils.objectToJson(event)).doesNotContain(originalMail));
    }

    @Test
    void createAndAddBothRequireTheCertainMainRecipientFromTheSavedCard() {
        qslCall("a1", "EA8/BG4X/P", "BG4X");
        assertThat(service.forCard(alice, "a", "a1").block().recipientCallsign()).isEqualTo("BG4X");
        status(409, () -> service.create(alice, "a", command(group("a", "BG4Y", null, "a1"))).block());
        assertThat(parcels).isEmpty();
        var created = service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block();
        assertThat(created.recipient()).isEqualTo("共同收件人");
        assertThat(created.groups().getFirst().recipientCallsign()).isEqualTo("BG4X");
        status(409, () -> service.addCards(alice, "a", created.parcelId(), new ParcelModels.AddCards(UUID.randomUUID().toString(),
            created.version(), List.of(group("a", "BG4Y", null, "a2")))).block());
        assertThat(parcels.get(created.parcelId()).getMetadata().getVersion()).isEqualTo(created.version());
        var added = service.addCards(alice, "a", created.parcelId(), new ParcelModels.AddCards(UUID.randomUUID().toString(),
            created.version(), List.of(group("a", "BG4X", null, "a2")))).block();
        assertThat(added.groups().getFirst().cardIds()).containsExactly("a1", "a2");
    }

    private static Card.QsoSnapshot snapshot(String id, String call) {
        return snapshot(id, call, null);
    }

    private static Card.QsoSnapshot snapshot(String id, String call, String subject) {
        return new Card.QsoSnapshot("qso-" + id, "activity", new com.bi1kbu.qsl.qso.QsoFields(
            java.time.LocalDate.of(2026, 10, 28), "00:00", "BI1A", call, "SSB", "20m", null, "北京", null, "东京", null, null, subject, null, null, null, null, null, null, null, null), null);
    }
    @Test
    void capabilityCannotBeRecombinedWithAnotherParcelOrGroupEvenWithSameCallsignText() {
        var first = dispatch(admin, null, mixed());
        var other = dispatch(admin, "a", service.create(admin, "a",
            command(group("a", "BG4X", null, "a3"))).block());
        var a = access(first, first.groups().getFirst().groupId());
        var b = access(first, first.groups().get(1).groupId());
        var before = JsonUtils.objectToJson(parcels);
        for (var invalid : List.of(
            new ParcelModels.PublicAccess(a.parcelId(), b.groupId(), a.token(), "ALL_RECEIVED"),
            new ParcelModels.PublicAccess(other.parcelId(), a.groupId(), a.token(), "ALL_RECEIVED"),
            new ParcelModels.PublicAccess(a.parcelId(), a.groupId(), "!".repeat(43), "ALL_RECEIVED"))) {
            status(404, () -> service.publicView(invalid).block());
            status(404, () -> service.confirm(invalid).block());
        }
        status(400, () -> service.confirm(new ParcelModels.PublicAccess(a.parcelId(), a.groupId(), a.token(), null)).block());
        assertThat(JsonUtils.objectToJson(parcels)).isEqualTo(before);
        assertThat(events.values()).noneMatch(event -> event.action().equals("CONFIRM_RECEIPT"));
    }

    @Test
    void emptyHistoricalGroupAndItsTokenRemainUnusableAfterSameRecipientReturns() {
        qslCall("a3", "BG4Y");
        var created = service.create(alice, "a", command(group("a", "BG4X", null, "a1"),
            group("a", "BG4Y", null, "a3"))).block();
        var old = access(created, created.groups().getFirst().groupId());
        status(404, () -> service.publicView(old).block());
        var returned = service.removeCard(alice, "a", created.parcelId(), returning(created, "a1")).block();
        var added = service.addCards(alice, "a", created.parcelId(), new ParcelModels.AddCards(
            UUID.randomUUID().toString(), returned.version(), List.of(group("a", "BG4X", null, "a2")))).block();
        var sent = dispatch(alice, "a", added);
        var replacement = sent.groups().stream().filter(value -> value.active()
            && value.recipientCallsign().equals("BG4X")).findFirst().orElseThrow();
        status(404, () -> service.link(alice, "a", sent.parcelId(), old.groupId()).block());
        status(404, () -> service.publicView(old).block());
        status(404, () -> service.confirm(old).block());
        status(404, () -> service.confirm(new ParcelModels.PublicAccess(sent.parcelId(), replacement.groupId(),
            old.token(), "ALL_RECEIVED")).block());
        var confirmed = service.confirm(access(sent, replacement.groupId())).block();
        assertThat(confirmed.cards()).extracting(ParcelModels.PublicCard::cardId).containsExactly("a2");
        assertThat(service.status(alice, "a", sent.parcelId()).block().groups())
            .filteredOn(value -> value.receipt() != null).extracting(ParcelModels.GroupView::groupId)
            .containsExactly(replacement.groupId());
    }

    @Test
    void alreadyConfirmedGroupCannotClearAnotherGroupsPendingConfirmation() {
        var sent = dispatch(admin, null, mixed());
        var a = access(sent, sent.groups().getFirst().groupId());
        var b = access(sent, sent.groups().get(1).groupId());
        var first = service.confirm(a).block();
        failAuditScope = "b";
        status(503, () -> service.confirm(b).block());
        var pending = parcels.get(sent.parcelId()).getPendingAudit();
        failAuditScope = null;
        status(404, () -> service.confirm(a).block());
        status(404, () -> service.publicView(a).block());
        assertThat(parcels.get(sent.parcelId()).getPendingAudit()).isEqualTo(pending);
        var recovered = service.confirm(b).block();
        assertThat(recovered.confirmedAt()).isEqualTo(pending.occurredAt());
        assertThat(service.confirm(a).block()).isEqualTo(first);
        assertThat(events.values()).filteredOn(event -> event.action().equals("CONFIRM_RECEIPT")).hasSize(2);
    }

    private void qslCall(String id, String call) {
        qslCall(id, call, null);
    }

    private void qslCall(String id, String call, String subject) {
        var card = cards.get(id); var s = card.getSpec();
        card.setSpec(new Card.Spec(s.callsignId(), s.cardDesignId(), s.designName(), List.of(snapshot(id, call, subject)),
            s.stage(), s.released(), s.deleted(), s.release(), s.deletion(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
    }
    private void eyeCall(String id, String call) {
        var card = cards.get(id); var old = card.getEyeball(); var fields = old.fields();
        card.setEyeball(new Card.EyeballSnapshot(old.exchangeId(), new EyeballFields(fields.stationCallsign(), call,
            fields.exchangeDate(), fields.exchangeTime(), fields.location(), fields.message()), old.kind(), old.occasion()));
    }

    private ParcelModels.ParcelView mixed() {
        eyeCall("a2", "BG4Y");
        return service.create(admin, null, command(group("a", "BG4X", "a@example.test", "a1"),
            group("b", "BG4X", "b@example.test", "b1"), group("a", "BG4Y", null, "a2"))).block();
    }
    private ParcelModels.CreateParcel command(ParcelModels.GroupInput... groups) {
        return new ParcelModels.CreateParcel(UUID.randomUUID().toString(), Parcel.Route.DIRECT, null, null,
            "共同收件人", null, "共同实际地址", null, null, null, List.of(groups));
    }
    private ParcelModels.GroupInput group(String scope, String recipient, String email, String... ids) {
        return new ParcelModels.GroupInput(scope, recipient, email, java.util.Arrays.stream(ids)
            .map(id -> new ParcelModels.CardReference(id, cards.get(id).getMetadata().getVersion())).toList());
    }
    @Test
    void partialRecallCanJoinNewCardsWhileOldAndNewConfirmationsStayIndependent() {
        var originalCards = JsonUtils.objectToJson(cards);
        var old = dispatch(alice, "a", service.create(alice, "a", command(group("a", "BG4X", null, "a1", "a2"))).block());
        var oldAccess = access(old, old.groups().getFirst().groupId());
        var request = new ParcelModels.RecallCard(UUID.randomUUID().toString(), old.version(), "a1", cards.get("a1").getMetadata().getVersion(), "退件已收到");
        var recalled = service.recallCard(alice, "a", old.parcelId(), request).block();
        assertThat(recalled.groups().getFirst().cardIds()).containsExactly("a1", "a2");
        assertThat(parcels.get(old.parcelId()).relatedCardIds()).containsExactly("a2");
        assertThat(recalled.recalls()).singleElement().satisfies(item -> assertThat(item.note()).isEqualTo("退件已收到"));
        var next = service.create(alice, "a", command(group("a", "BG4X", null, "a1", "a3"))).block();
        assertThat(next.resendOrigins()).containsExactly(new Parcel.ResendOrigin("a1", old.parcelId(), request.requestId()));
        assertThat(service.publicView(oldAccess).block().hasSubsequentShipment()).isTrue();
        assertThat(service.publicView(oldAccess).block().cards()).extracting(ParcelModels.PublicCard::cardId).containsExactly("a1", "a2");
        var oldReceipt = service.confirm(oldAccess).block();
        assertThat(service.recallCard(alice, "a", old.parcelId(), request).block().recalls()).isEqualTo(recalled.recalls());
        var sent = dispatch(alice, "a", next);
        var newAccess = access(sent, sent.groups().getFirst().groupId());
        assertThat(service.publicView(newAccess).block().confirmedAt()).isNull();
        assertThat(service.confirm(newAccess).block().confirmedAt()).isNotNull();
        assertThat(service.publicView(oldAccess).block().confirmedAt()).isEqualTo(oldReceipt.confirmedAt());
        assertThat(JsonUtils.objectToJson(cards)).isEqualTo(originalCards);
        assertThat(service.forCard(alice, "a", "a1").block().parcel().parcelId()).isEqualTo(next.parcelId());
    }

    @Test
    void recallRequiresActualDispatchUnconfirmedGroupCurrentVersionsAndAuthorization() {
        var pending = service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block();
        status(409, () -> service.recallCard(alice, "a", pending.parcelId(), recall(pending, "a1")).block());
        var sent = dispatch(alice, "a", pending);
        var command = recall(sent, "a1");
        status(400, () -> service.recallCard(alice, "a", sent.parcelId(), new ParcelModels.RecallCard("bad", sent.version(), "a1", 1L, null)).block());
        status(409, () -> service.recallCard(alice, "a", sent.parcelId(), new ParcelModels.RecallCard(command.requestId(), pending.version(), "a1", command.cardVersion(), null)).block());
        status(409, () -> service.recallCard(alice, "a", sent.parcelId(), new ParcelModels.RecallCard(command.requestId(), sent.version(), "a1", 0L, null)).block());
        service.confirm(access(sent, sent.groups().getFirst().groupId())).block();
        var current = service.get(alice, "a", sent.parcelId()).block();
        status(409, () -> service.recallCard(alice, "a", sent.parcelId(), recall(current, "a1")).block());
        assertThat(parcels.get(sent.parcelId()).getRecalls()).isEmpty();
        assertThat(parcels.get(sent.parcelId()).relatedCardIds()).containsExactly("a1");
    }

    @Test
    void cancellingWrongRecallRequiresManagementAndCannotEraseAnyRepackingHistory() {
        var sent = dispatch(alice, "a", service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block());
        var request = recall(sent, "a1");
        var recalled = service.recallCard(alice, "a", sent.parcelId(), request).block();
        var cancel = new ParcelModels.CancelRecall(UUID.randomUUID().toString(), recalled.version(), request.requestId(), "实际取回的是另一张");
        when(callsigns.requireCardManagement(eq(alice), eq("a"))).thenReturn(Mono.error(forbidden()));
        status(403, () -> service.cancelRecall(alice, "a", sent.parcelId(), cancel).block());
        var undone = service.cancelRecall(admin, "a", sent.parcelId(), cancel).block();
        assertThat(undone.recalls().getFirst().cancellation().reason()).isEqualTo(cancel.reason());
        assertThat(parcels.get(sent.parcelId()).relatedCardIds()).containsExactly("a1");
        var second = recall(undone, "a1");
        var again = service.recallCard(alice, "a", sent.parcelId(), second).block();
        var next = service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block();
        service.removeCard(alice, "a", next.parcelId(), returning(next, "a1")).block();
        status(409, () -> service.cancelRecall(admin, "a", sent.parcelId(), new ParcelModels.CancelRecall(UUID.randomUUID().toString(), again.version(), second.requestId(), "不能删除后续历史")).block());
        assertThat(parcels.get(sent.parcelId()).getRecalls()).hasSize(2);
    }

    @Test
    void mixedRecallAuditFailureHoldsMembershipAndRecoveryPreservesPerInstancePrivacy() {
        var sent = dispatch(admin, null, service.create(admin, null, command(group("a", "BG4X", "a@example.test", "a1"), group("b", "BG4X", "b@example.test", "b1"))).block());
        var command = recall(sent, "a1");
        status(403, () -> service.recallCard(alice, "a", sent.parcelId(), command).block());
        failAuditScope = "b";
        status(503, () -> service.recallCard(admin, null, sent.parcelId(), command).block());
        var original = parcels.get(sent.parcelId()).getRecalls().getFirst();
        assertThat(parcels.get(sent.parcelId()).relatedCardIds()).containsExactlyInAnyOrder("a1", "b1");
        status(409, () -> service.create(alice, "a", command(group("a", "BG4X", null, "a1"))).block());
        status(404, () -> service.publicView(access(sent, sent.groups().getFirst().groupId())).block());
        status(404, () -> service.publicView(access(sent, sent.groups().getLast().groupId())).block());
        failAuditScope = null;
        var restored = service.recallCard(admin, null, sent.parcelId(), command).block();
        assertThat(restored.recalls()).containsExactly(original);
        assertThat(parcels.get(sent.parcelId()).relatedCardIds()).containsExactly("b1");
        assertThat(service.get(admin, "b", sent.parcelId()).block().recalls()).isEmpty();
        assertThat(events.values()).filteredOn(event -> event.action().equals("RECALL_CARD") && event.callsignId().equals("b"))
            .singleElement().satisfies(event -> assertThat(event.changes()).containsExactly(
                new AuditEvent.Change("movementRequestId", null, command.requestId())));
    }

    private ParcelModels.RecallCard recall(ParcelModels.ParcelView parcel, String cardId) {
        return new ParcelModels.RecallCard(UUID.randomUUID().toString(), parcel.version(), cardId, cards.get(cardId).getMetadata().getVersion(), null);
    }

    private ParcelModels.MoveCard returning(ParcelModels.ParcelView parcel, String cardId) {
        return new ParcelModels.MoveCard(UUID.randomUUID().toString(), parcel.version(), cardId, cards.get(cardId).getMetadata().getVersion());
    }
    private ParcelModels.ParcelView dispatch(Actor actor, String scope, ParcelModels.ParcelView value) {
        return service.dispatch(actor, scope, value.parcelId(), new ParcelModels.DispatchParcel(value.version(), "邮政", null)).block();
    }
    private ParcelModels.PublicAccess access(ParcelModels.ParcelView parcel, String groupId) {
        var group = parcels.get(parcel.parcelId()).getSpec().groups().stream().filter(value -> value.groupId().equals(groupId)).findFirst().orElseThrow();
        return new ParcelModels.PublicAccess(parcel.parcelId(), groupId, group.token(), "ALL_RECEIVED");
    }
    private Card card(String id) {
        var card = new Card(); card.setMetadata(RequestIdentity.metadata(id)); card.getMetadata().setVersion(1L);
        String scope = id.substring(0, 1);
        card.setSpec(new Card.Spec(scope, "design-" + scope, "卡款", List.of(snapshot(id, "BG4X")), Card.Stage.MADE,
            false, false, null, null, "alice", NOW, "alice", NOW));
        card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, "alice", NOW)); return card;
    }
    private Parcel persist(Parcel value, long version) {
        value.getMetadata().setVersion(version); var copy = copy(value, Parcel.class); parcels.put(value.getMetadata().getName(), copy); return copy(copy, Parcel.class);
    }
    private static ResponseStatusException forbidden() { return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权"); }
    private static <T> T copy(T value, Class<T> type) { return JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type); }
    private static void status(int code, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(code));
    }
}
