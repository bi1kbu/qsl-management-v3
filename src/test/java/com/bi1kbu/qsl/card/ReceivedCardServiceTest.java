package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedImages;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedModels;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.received.ReceivedService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class ReceivedCardServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant AT = Instant.parse("2026-10-28T01:02:03Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final ReceivedImages images = mock(ReceivedImages.class);
    private final CardOperations cardOperations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReceivedOperations receivedOperations = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReceivedCardLinks links = new ReceivedCardLinks(client, callsigns);
    private final ReceivedCardService service = new ReceivedCardService(client, callsigns, cardOperations,
        receivedOperations, audit, links);
    private final ReceivedService receipts = new ReceivedService(client, callsigns, receivedOperations,
        audit, images, cardOperations, links, (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    private final Actor operator = new Actor("operator", false, false, true);
    private final Actor manager = new Actor("manager", false, true, true);
    private final Map<String, Card> cards = new LinkedHashMap<>();
    private final Map<String, ReceivedItem> items = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final AtomicBoolean auditFailure = new AtomicBoolean();
    private final CallsignInstance instance = new CallsignInstance();

    @BeforeEach
    void storage() {
        cardOperations.indexesReady();
        receivedOperations.indexesReady();
        instance.setMetadata(RequestIdentity.metadata("scope"));
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "manager", "activity", true, false,
            "manager", AT, "manager", AT, AT, 0));
        for (var actor : List.of(operator, manager)) {
            when(callsigns.requireAccessible(actor, "scope")).thenReturn(Mono.just(instance));
            when(callsigns.requireOperation(actor, "scope", PermissionNode.P03)).thenReturn(Mono.just(instance));
            when(callsigns.requireManagement(actor, "scope", PermissionNode.P03)).thenReturn(actor == manager
                ? Mono.just(instance) : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "须P03管理")));
            when(callsigns.permissions(actor, instance)).thenReturn(Mono.just(permissions(actor == manager, actor == manager, false)));
        }
        cards.put("card-a", card("card-a", "BG1ABC/P"));
        cards.put("card-b", card("card-b", "BG1ABC/P"));
        items.put("received-a", item("received-a", 1));
        items.put("received-b", item("received-b", 2));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(cards.get(call.getArgument(1)), Card.class)));
        when(client.fetch(eq(ReceivedItem.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(items.get(call.getArgument(1)), ReceivedItem.class)));
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.fromSupplier(() -> persistCard(call.getArgument(0))));
        when(client.update(any(ReceivedItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            ReceivedItem value = call.getArgument(0);
            var stored = items.get(value.getMetadata().getName());
            if (!stored.getMetadata().getVersion().equals(value.getMetadata().getVersion())) { throw new OptimisticLockingFailureException("stale"); }
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            items.put(value.getMetadata().getName(), copy(value, ReceivedItem.class));
            return copy(value, ReceivedItem.class);
        }));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(ReceivedItem.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() -> {
            ListOptions query = call.getArgument(1);
            for (String id : cards.keySet()) {
                var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
                    .andQuery(equal("pendingReceivedMoveCards", id)).build();
                if (query.equals(expected)) {
                    return Flux.fromIterable(items.values()).filter(item -> item.pendingMoveCards().contains(id))
                        .map(item -> copy(item, ReceivedItem.class));
                }
            }
            var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
                .andQuery(equal("softDeleted", "false")).andQuery(equal("spec.fields.kind", "EYEBALL"))
                .andQuery(equal("callSubject", "BG1ABC")).build();
            if (query.equals(expected)) {
                return Flux.fromIterable(items.values()).filter(item -> !item.isSoftDeleted()
                    && item.getSpec().fields().kind() == ReceivedItem.Kind.EYEBALL
                    && "BG1ABC".equals(item.callSubject()))
                    .map(item -> copy(item, ReceivedItem.class));
            }
            return Flux.error(new AssertionError("Unexpected receipt query: " + query));
        }));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() -> {
            assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.by(
                Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")));
            ListOptions query = call.getArgument(1);
            var exact = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
                .andQuery(equal("voided", "false")).andQuery(equal("spec.released", "false"))
                .andQuery(equal("spec.deleted", "false")).andQuery(equal("auditPending", "false"))
                .andQuery(equal("snapshotCallSubjects", "BG1ABC")).build();
            if (query.equals(exact)) {
                return Flux.fromIterable(cards.values()).filter(card -> "scope".equals(card.getSpec().callsignId())
                    && card.ownsCurrentRelations() && !card.getSpec().deleted() && card.getPendingAudit() == null
                    && card.counterpartSubjects().contains("BG1ABC")).map(card -> copy(card, Card.class));
            }
            for (String id : items.keySet()) {
                for (boolean current : List.of(true, false)) {
                    var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
                        .andQuery(equal(current ? "currentReceivedIds" : "allReceivedIds", id)).build();
                    if (query.equals(expected)) {
                        return Flux.fromIterable(new ArrayList<>(cards.values())).filter(card -> "scope".equals(card.getSpec().callsignId()))
                            .filter(card -> (current ? card.currentReceivedIds() : card.allReceivedIds()).contains(id)).map(card -> copy(card, Card.class));
                    }
                }
            }
            return Flux.error(new AssertionError("Unexpected association query: " + query));
        }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            if (auditFailure.get()) { throw new IllegalStateException("audit offline"); }
            AuditEvent event = call.getArgument(0);
            var old = events.putIfAbsent(event.id(), event);
            if (old != null) { assertThat(event).isEqualTo(old); }
        }));
        when(images.select(any(Actor.class), anyList(), anyList())).thenReturn(Mono.just(List.of()));
        when(images.view(anyList())).thenReturn(Mono.just(List.of()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unissuedBlankRejectsManualReceiptLinkEvenForManagement(boolean management) {
        var blank = cards.get("card-a");
        blank.setPreissue(new Card.Preissue("preissue-request", "digest", 1, 1, null));
        blank.setEyeball(new Card.EyeballSnapshot(null,
            new EyeballFields(null, null, null, null, null, null), EyeballExchange.Kind.OFFLINE, null));
        blank.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, "manager", AT));

        assertThatThrownBy(() -> service.link(management ? manager : operator, "scope", "received-a",
            command("card-a", "received-a", "人工核对")).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                assertThat(error.getReason()).contains("预制空白卡");
            });
        assertThat(cards.get("card-a").getReceivedLinks()).isEmpty();
        assertThat(events).isEmpty();
        verify(client, never()).update(any(Card.class));
        verify(client, never()).update(any(ReceivedItem.class));
    }

    @Test
    void oneCardAcceptsMultipleReceiptsWithoutMutatingReceiptsOrTheirSources() {
        var first = service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        var second = service.link(operator, "scope", "received-b", command("card-a", "received-b", null)).block();
        assertThat(first.current()).isTrue();
        assertThat(second.current()).isTrue();
        assertThat(cards.get("card-a").currentReceivedIds()).containsExactlyInAnyOrder("received-a", "received-b");
        assertThat(service.forCard(operator, "scope", "card-a").block().items()).hasSize(2).allSatisfy(view -> assertThat(view.current()).isTrue());
        assertThat(events.values().stream().filter(event -> event.action().equals("LINK_RECEIVED"))).hasSize(2);
        assertThat(cards).hasSize(2);
        assertThat(items.get("received-a").getMetadata().getVersion()).isEqualTo(4);
        verify(client, never()).update(any(ReceivedItem.class));
        verify(client, never()).create(any(Card.class));
    }

    @Test
    void voidEndsCurrentLinkAndAllowsNormalRelinkingWithoutTransferringHistory() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        var old = cards.get("card-a"); var link = old.getReceivedLinks().getFirst();
        old.setVoiding(new Card.Voiding(old.getMetadata().getVersion(), "印错", "manager", AT.plusSeconds(60)));
        assertThat(service.forReceived(operator, "scope", "received-a").block().items()).singleElement()
            .satisfies(item -> { assertThat(item.current()).isFalse(); assertThat(item.voided()).isTrue(); });
        assertThat(service.link(operator, "scope", "received-a", command("card-b", "received-a", null)).block().current()).isTrue();
        assertThat(old.getReceivedLinks()).containsExactly(link);
        assertThat(old.getSpec().released()).isFalse();
        assertStatus(409, () -> service.link(operator, "scope", "received-b", command("card-a", "received-b", null)).block());
    }

    @Test
    void voidingAnAlreadyManuallyUnlinkedCardDoesNotBypassTheManagementRequirement() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.unlink(manager, "scope", "received-a", "card-a", new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), cards.get("card-a").getMetadata().getVersion(), "选错")).block();
        cards.get("card-a").setVoiding(new Card.Voiding(1L, "损坏", "manager", AT.plusSeconds(90)));
        assertStatus(403, () -> service.link(operator, "scope", "received-a", command("card-b", "received-a", "更正关联")).block());
    }

    @Test
    void currentPairUniquenessScopeVersionsAndPendingAuditAreEnforced() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.link(operator, "scope", "received-a", command("card-b", "received-a", null)).block();
        assertThat(links.forReceived("scope", "received-a", true).block()).hasSize(2);
        assertStatus(409, () -> service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block());
        var command = command("card-b", "received-b", null);
        assertStatus(409, () -> service.link(operator, "scope", "received-b", new ReceivedCardModels.Link(command.requestId(), "card-b", 0L, 4L, null)).block());
        assertStatus(409, () -> service.link(operator, "scope", "received-b", new ReceivedCardModels.Link(command.requestId(), "card-b", command.cardVersion(), 0L, null)).block());
        items.get("received-b").setPendingAudit(event("pending", "ReceivedItem"));
        assertStatus(409, () -> service.link(operator, "scope", "received-b", command).block());
        items.get("received-b").setPendingAudit(null);
        cards.get("card-b").setPendingAudit(event("pending", "Card"));
        assertStatus(409, () -> service.link(operator, "scope", "received-b", command).block());
        cards.get("card-b").setPendingAudit(null);
        var s = cards.get("card-b").getSpec();
        cards.get("card-b").setSpec(new Card.Spec("other", s.cardDesignId(), s.designName(), s.qsoSnapshots(),
            s.stage(), s.released(), s.deleted(), s.release(), s.deletion(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        assertStatus(404, () -> service.link(operator, "scope", "received-b", command).block());
    }

    @Test
    void historicalRematchOffersAmbiguousCandidatesAndAllowsSelectingSeveralCards() {
        cards.put("card-b", card("card-b", "BG1ABC"));
        var item = items.get("received-a");
        fields(item, new ReceivedFields(ReceivedItem.Kind.EYEBALL, " bg1abc/p ", null, null, null));
        var result = service.rematch(operator, "scope", "received-a",
            new ReceivedCardModels.MatchRequest(item.getMetadata().getVersion())).block();
        assertThat(result.status()).isEqualTo(ReceivedCardModels.MatchStatus.CANDIDATES);
        assertThat(result.candidates()).extracting(ReceivedCardModels.Candidate::cardId).containsExactly("card-a", "card-b");
        assertThat(links.forReceived("scope", "received-a", true).block()).isEmpty();
        for (var card : result.candidates()) {
            service.link(operator, "scope", "received-a", new ReceivedCardModels.Link(UUID.randomUUID().toString(),
                card.cardId(), card.cardVersion(), result.receivedVersion(), null)).block();
        }
        assertThat(links.forReceived("scope", "received-a", true).block()).hasSize(2);
        assertThat(items.get("received-a").getSpec()).isEqualTo(item.getSpec());
    }

    @Test
    void automaticMatchRecoversItsAuditWithoutRepeatingTheAssociation() {
        cards.put("card-b", card("card-b", "BG1ABCD/P"));
        var item = items.get("received-a");
        fields(item, new ReceivedFields(ReceivedItem.Kind.EYEBALL, "BG1ABC/MM", null, null, null));
        var snapshot = cards.get("card-a").getEyeball();
        auditFailure.set(true);
        assertStatus(503, () -> service.rematch(operator, "scope", "received-a",
            new ReceivedCardModels.MatchRequest(item.getMetadata().getVersion())).block());
        assertThat(items.get("received-a").isMatchPending()).isTrue();
        assertThat(cards.get("card-a").currentReceivedIds()).containsExactly("received-a");
        assertThat(cards.get("card-b").currentReceivedIds()).isEmpty();
        auditFailure.set(false);
        var ready = service.rematch(manager, "scope", "received-a", new ReceivedCardModels.MatchRequest(
            items.get("received-a").getMetadata().getVersion())).block();
        assertThat(ready.status()).isEqualTo(ReceivedCardModels.MatchStatus.LINKED);
        assertThat(items.get("received-a").isMatchPending()).isFalse();
        assertThat(cards.get("card-a").getEyeball()).isEqualTo(snapshot);
        assertThat(cards.get("card-a").getReceivedLinks()).singleElement().satisfies(link ->
            assertThat(link.actor()).isEqualTo(operator.username()));
        assertThat(events.values()).filteredOn(event -> event.action().equals("AUTO_LINK_RECEIVED")).hasSize(1);
    }

    @Test
    void newCardMatchingSkipsAssociatedReceiptsAndNeverRevivesAnUnlinkedPair() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.unlink(manager, "scope", "received-a", "card-a", new ReceivedCardModels.Unlink(UUID.randomUUID().toString(),
            cards.get("card-a").getMetadata().getVersion(), "已人工更正")).block();
        service.link(operator, "scope", "received-b", command("card-b", "received-b", null)).block();
        cards.get("card-b").setSpec(cards.get("card-b").getSpec().deletedBy("manager", AT.plusSeconds(60)));
        var unlinkedReceipt = item("received-c", 3);
        fields(unlinkedReceipt, new ReceivedFields(ReceivedItem.Kind.EYEBALL, "BG1ABC/MM", null, null, null));
        items.put("received-c", unlinkedReceipt);
        var other = item("received-other", 4);
        fields(other, new ReceivedFields(ReceivedItem.Kind.OTHER, "BG1ABC/P", null, "纪念物", null, "ONLINE_EYEBALL"));
        items.put("received-other", other);
        cards.get("card-a").setReceivedMatchPending(true);
        service.resumeCardMatching(operator, "scope", "card-a").block();
        service.resumeCardMatching(operator, "scope", "card-a").block();
        assertThat(cards.get("card-a").isReceivedMatchPending()).isFalse();
        assertThat(cards.get("card-a").currentReceivedIds()).containsExactly("received-c");
        assertThat(cards.get("card-b").currentReceivedIds()).containsExactly("received-b");
        assertThat(cards.get("card-a").getReceivedLinks()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void moveResumesAfterUnknownTargetWriteAndPreservesOtherCurrentEdges(boolean committed) {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.link(operator, "scope", "received-a", command("card-b", "received-a", null)).block();
        cards.put("card-c", card("card-c", "BG1ABC/P"));
        var command = new ReceivedCardModels.Move(UUID.randomUUID().toString(),
            cards.get("card-a").getMetadata().getVersion(), "card-c", 1L, 4L, "移至正确卡片");
        assertStatus(403, () -> service.move(operator, "scope", "received-a", "card-a", command).block());
        var alreadyLinked = new ReceivedCardModels.Move(UUID.randomUUID().toString(), command.sourceCardVersion(),
            "card-b", cards.get("card-b").getMetadata().getVersion(), 4L, command.reason());
        assertStatus(409, () -> service.move(manager, "scope", "received-a", "card-a", alreadyLinked).block());
        assertThat(cards.get("card-a").currentReceivedIds()).containsExactly("received-a");
        var failed = new AtomicBoolean();
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.defer(() -> {
            Card value = call.getArgument(0);
            if ("card-c".equals(value.getMetadata().getName()) && failed.compareAndSet(false, true)) {
                if (committed) { persistCard(value); }
                return Mono.error(new IllegalStateException("unknown target write outcome"));
            }
            return Mono.just(persistCard(value));
        }));
        assertStatus(503, () -> service.move(manager, "scope", "received-a", "card-a", command).block());
        assertThat(cards.get("card-a").currentReceivedIds()).isEmpty();
        assertThat(cards.get("card-b").currentReceivedIds()).containsExactly("received-a");
        assertThat(items.get("received-a").pendingMoveCards()).containsExactlyInAnyOrder("card-a", "card-c");
        var rebuilt = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        rebuilt.indexesReady();
        var resumed = new ReceivedCardService(client, callsigns, rebuilt, receivedOperations, audit, links);
        assertStatus(409, () -> links.requireNoPendingMove("scope", "card-c").block());
        var result = resumed.resumeMove(manager, "scope", "received-a",
            new ReceivedCardModels.ResumeMove(command.requestId())).block();
        assertThat(result.completedAt()).isNotNull();
        assertThat(resumed.move(manager, "scope", "received-a", "card-a", command).block()).isEqualTo(result);
        assertThat(items.get("received-a").pendingMoveCards()).isEmpty();
        assertThat(cards.get("card-a").getReceivedLinks()).singleElement().satisfies(link ->
            assertThat(link.unlink().requestId()).isEqualTo(command.requestId()));
        assertThat(cards.get("card-b").currentReceivedIds()).containsExactly("received-a");
        assertThat(cards.get("card-c").currentReceivedIds()).containsExactly("received-a");
        assertThat(events.values()).filteredOn(event -> event.action().startsWith("MOVE_RECEIVED_")).hasSize(2);
    }

    @Test
    void differencesRequireReasonWhileSameSubjectWithAnotherSuffixKeepsTheOriginalFacts() {
        var item = items.get("received-a");
        fields(item, new ReceivedFields(ReceivedItem.Kind.QSL, "bg2abc", "2026-10-28", null, null));
        assertStatus(400, () -> service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block());
        var mismatch = command("card-a", "received-a", "已人工核对卡型及呼号");
        assertThat(service.link(operator, "scope", "received-a", mismatch).block().current()).isTrue();
        assertThat(events.values().stream().filter(event -> event.action().equals("LINK_RECEIVED")).findFirst().orElseThrow().changes())
            .anySatisfy(change -> { assertThat(change.field()).isEqualTo("differences"); assertThat(change.after()).contains("BG2ABC", "BG1ABC", "type"); });
        fields(items.get("received-b"), new ReceivedFields(ReceivedItem.Kind.EYEBALL, "BG1ABC/MM", "2026-10-28", null, null));
        assertThat(service.link(operator, "scope", "received-b", command("card-a", "received-b", null)).block().current()).isTrue();
        assertThat(items.get("received-b").getSpec().fields().call()).isEqualTo("BG1ABC/MM");
        assertThat(cards.get("card-a").getEyeball().fields().call()).isEqualTo("BG1ABC/P");
    }

    @Test
    void unresolvedSubjectsRequireManualConfirmationEvenWhenTheRawCallsCoincide() {
        cards.put("card-a", card("card-a", "F/BG1ABC/P"));
        var item = items.get("received-a");
        fields(item, new ReceivedFields(ReceivedItem.Kind.EYEBALL, "F/BG1ABC/P", "2026-10-28", null, null));

        var result = service.rematch(operator, "scope", "received-a",
            new ReceivedCardModels.MatchRequest(item.getMetadata().getVersion())).block();

        assertThat(result.status()).isEqualTo(ReceivedCardModels.MatchStatus.MANUAL);
        assertThat(result.candidates()).isEmpty();
        assertStatus(400, () -> service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block());
        assertThat(service.link(operator, "scope", "received-a",
            command("card-a", "received-a", "人工核对来卡原值")).block().current()).isTrue();
        assertThat(events.values()).filteredOn(event -> event.action().equals("LINK_RECEIVED")).singleElement()
            .satisfies(event -> assertThat(event.changes()).anySatisfy(change -> {
                assertThat(change.field()).isEqualTo("differences");
                assertThat(change.after()).contains("F/BG1ABC/P（呼号主体未知）");
            }));
    }

    @Test
    void unlinkAndRelinkRequireManagementAndOriginalRequestsNeverReviveOldRelations() {
        var original = command("card-a", "received-a", null);
        service.link(operator, "scope", "received-a", original).block();
        var unlink = new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), cards.get("card-a").getMetadata().getVersion(), "人工更正选错卡片");
        assertStatus(403, () -> service.unlink(operator, "scope", "received-a", "card-a", unlink).block());
        assertStatus(400, () -> service.unlink(manager, "scope", "received-a", "card-a",
            new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), unlink.cardVersion(), " ")).block());
        assertThat(service.unlink(manager, "scope", "received-a", "card-a", unlink).block().current()).isFalse();
        var fact = cards.get("card-a").getReceivedLinks().getFirst();
        assertThat(service.link(operator, "scope", "received-a", original).block().current()).isFalse();
        assertThat(service.unlink(manager, "scope", "received-a", "card-a", unlink).block().current()).isFalse();
        assertStatus(403, () -> service.link(operator, "scope", "received-a", command("card-b", "received-a", "改链正确卡片")).block());
        assertStatus(409, () -> service.link(manager, "scope", "received-a", new ReceivedCardModels.Link(original.requestId(),
            "card-b", cards.get("card-b").getMetadata().getVersion(), original.receivedVersion(), "改目标重复原请求")).block());
        service.link(manager, "scope", "received-a", command("card-b", "received-a", "改链正确卡片")).block();
        assertStatus(409, () -> service.unlink(manager, "scope", "received-a", "card-b",
            new ReceivedCardModels.Unlink(unlink.requestId(), cards.get("card-b").getMetadata().getVersion(), unlink.reason())).block());
        assertThat(service.link(operator, "scope", "received-a", original).block().current()).isFalse();
        assertThat(cards.get("card-a").getReceivedLinks()).containsExactly(fact);
        assertThat(cards.get("card-b").currentReceivedIds()).containsExactly("received-a");
        assertStatus(409, () -> service.link(operator, "scope", "received-a", new ReceivedCardModels.Link(original.requestId(),
            original.cardId(), original.cardVersion(), original.receivedVersion(), "偷换原原因")).block());
    }

    @Test
    void aLaterReleasedAssociationAllowsOperationDespiteAnEarlierManualUnlink() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.unlink(manager, "scope", "received-a", "card-a", new ReceivedCardModels.Unlink(UUID.randomUUID().toString(),
            cards.get("card-a").getMetadata().getVersion(), "人工修正第一次关联")).block();
        service.link(manager, "scope", "received-a", command("card-b", "received-a", "管理员建立新的对应关系")).block();
        var latest = cards.get("card-b");
        Instant unlinkAt = cards.get("card-a").getReceivedLinks().getFirst().unlink().at();
        Instant linkAt = latest.getReceivedLinks().getFirst().at();
        Instant releaseAt = (linkAt.isAfter(unlinkAt) ? linkAt : unlinkAt).plusSeconds(1);
        latest.setSpec(latest.getSpec().releasedBy("manager", releaseAt));
        assertThat(links.managementRequired("scope", "received-a").block()).isFalse();
        assertThat(service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block().current()).isTrue();
        assertThat(cards.get("card-a").getReceivedLinks()).hasSize(2);
    }

    @Test
    void releasingAnOldManuallyUnlinkedCardDoesNotEraseTheManagementRequirement() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.unlink(manager, "scope", "received-a", "card-a", new ReceivedCardModels.Unlink(UUID.randomUUID().toString(),
            cards.get("card-a").getMetadata().getVersion(), "人工解除待核对")).block();
        var old = cards.get("card-a");
        old.setSpec(old.getSpec().releasedBy("manager", Instant.now()));
        assertThat(links.managementRequired("scope", "received-a").block()).isTrue();
        assertStatus(403, () -> service.link(operator, "scope", "received-a", command("card-b", "received-a", "不能绕过人工解除")).block());
        assertThat(service.link(manager, "scope", "received-a", command("card-b", "received-a", "管理员核对后重关联")).block().current()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"link", "unlink", "link-audit-replay", "unlink-audit-replay", "read-only-replay"})
    void pendingParcelReturnPreventsAssociationWritesAndAuditAcknowledgements(String action) {
        var original = command("card-a", "received-a", null);
        if (!action.equals("link")) {
            auditFailure.set(action.equals("link-audit-replay"));
            if (auditFailure.get()) { assertStatus(503, () -> service.link(operator, "scope", "received-a", original).block()); }
            else { service.link(operator, "scope", "received-a", original).block(); }
        }
        var unlink = new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), cards.get("card-a").getMetadata().getVersion(), "保留退包任务版本");
        if (action.equals("unlink-audit-replay")) {
            auditFailure.set(true);
            assertStatus(503, () -> service.unlink(manager, "scope", "received-a", "card-a", unlink).block());
        }
        auditFailure.set(false);
        var locked = copy(cards.get("card-a"), Card.class);
        var parcel = new Parcel(); parcel.setMetadata(RequestIdentity.metadata("returning-parcel"));
        parcel.setSpec(new Parcel.Spec(null, "fixture", List.of(new Parcel.ConfirmationGroup("group", "scope",
            "BI1KBU", "BG1ABC/P", List.of("card-a"), "token", null)), null, "manager", AT, "manager", AT));
        parcel.setPendingAudit(new AuditEvent("pending", AT, "manager", "scope", "Parcel", "returning-parcel", "REMOVE_CARD", List.of()));
        when(client.listAll(eq(Parcel.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.just(parcel));
        if (action.equals("read-only-replay")) {
            assertThat(service.link(operator, "scope", "received-a", original).block().current()).isTrue();
        } else if (action.startsWith("unlink")) {
            assertStatus(409, () -> service.unlink(manager, "scope", "received-a", "card-a", unlink).block());
        } else {
            assertStatus(409, () -> service.link(operator, "scope", "received-a", original).block());
        }
        assertThat(JSON.writeValueAsString(cards.get("card-a"))).isEqualTo(JSON.writeValueAsString(locked));
    }

    @Test
    void releaseDropsCurrentAssociationWithoutErasingHistoryOrCreationSource() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        var card = cards.get("card-a");
        card.setReceivedReply(new Card.ReceivedReply("received-a", "R-000001", "original-command-digest"));
        card.setSpec(card.getSpec().releasedBy("manager", AT.plusSeconds(5)));
        var history = service.forReceived(operator, "scope", "received-a").block();
        assertThat(history.items()).singleElement().satisfies(link -> assertThat(link.current()).isFalse());
        assertThat(card.currentReceivedIds()).isEmpty();
        assertThat(card.allReceivedIds()).containsExactly("received-a");
        assertThat(service.forCard(operator, "scope", "card-a").block().source().receivedNumber()).isEqualTo("R-000001");
        assertThat(links.forReceived("scope", "received-a", true).block()).isEmpty();
    }

    @Test
    void hiddenCounterpartsAndReplySourcesAreRedactedIndependently() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        cards.get("card-a").setReceivedReply(new Card.ReceivedReply("received-a", "R-000001", "private-digest"));
        items.get("received-a").setSoftDeleted(true);
        var hidden = service.forCard(operator, "scope", "card-a").block();
        assertThat(hidden.items()).singleElement().satisfies(link -> {
            assertThat(link.viewable()).isFalse(); assertThat(link.current()).isTrue();
            assertThat(link.receivedItemId()).isNull(); assertThat(link.receivedNumber()).isNull(); assertThat(link.actor()).isNull();
        });
        assertThat(hidden.source().viewable()).isFalse();
        assertThat(JSON.writeValueAsString(hidden)).doesNotContain("received-a", "R-000001", "private-digest", "operator");
        assertStatus(403, () -> service.forReceived(operator, "scope", "received-a").block());
        assertThat(service.forCard(manager, "scope", "card-a").block().items().getFirst().receivedDeleted()).isTrue();
        items.get("received-a").setSoftDeleted(false);
        cards.get("card-a").setSpec(cards.get("card-a").getSpec().deletedBy("manager", AT.plusSeconds(1)));
        assertThat(service.forReceived(operator, "scope", "received-a").block().items()).singleElement()
            .satisfies(link -> { assertThat(link.viewable()).isFalse(); assertThat(link.cardId()).isNull(); });
        assertStatus(403, () -> service.forCard(operator, "scope", "card-a").block());
        assertStatus(409, () -> service.link(manager, "scope", "received-b", command("card-a", "received-b", null)).block());
        items.get("received-b").setSoftDeleted(true);
        assertStatus(409, () -> service.link(manager, "scope", "received-b", command("card-b", "received-b", null)).block());
    }

    @Test
    void receiptCorrectionMayRetainAcceptedDifferencesOrRemoveThemButCannotIntroduceNewOnes() {
        var item = items.get("received-a");
        fields(item, new ReceivedFields(ReceivedItem.Kind.QSL, "BG2OTHER", "2026-10-28", null, "原备注"));
        service.link(operator, "scope", "received-a", command("card-a", "received-a", "人工已核对差异")).block();
        var edited = receipts.edit(operator, "scope", "received-a", edit(item, ReceivedItem.Kind.QSL, "BG2OTHER", "仅改备注")).block();
        assertThat(edited.fields().note()).isEqualTo("仅改备注");
        receipts.edit(operator, "scope", "received-a", edit(items.get("received-a"), ReceivedItem.Kind.QSL, "BG1ABC/P", "修正为一致呼号")).block();
        assertStatus(409, () -> receipts.edit(operator, "scope", "received-a",
            edit(items.get("received-a"), ReceivedItem.Kind.QSL, "BG3NEW", "产生新差异")).block());
        receipts.edit(operator, "scope", "received-a", edit(items.get("received-a"), ReceivedItem.Kind.EYEBALL, "BG1ABC/MM", null)).block();
        assertStatus(409, () -> receipts.edit(operator, "scope", "received-a",
            edit(items.get("received-a"), ReceivedItem.Kind.QSL, "BG1ABC/P", null)).block());
        var before = copy(cards.get("card-a"), Card.class);
        var proposed = copy(before, Card.class);
        proposed.setEyeball(new Card.EyeballSnapshot("exchange", new EyeballFields("BI1KBU", "BG4NEW", "2026-10-28", "12:34", null, null)));
        assertStatus(409, () -> links.requireCardEdit(before, proposed).block());
        assertThat(items.get("received-a").getSpec().fields().call()).isEqualTo("BG1ABC/MM");
    }

    @Test
    void originalPendingAuditIsRecoveredWithItsActorTimeAndOneEventIdentity() {
        var command = command("card-a", "received-a", null);
        auditFailure.set(true);
        assertStatus(503, () -> service.link(operator, "scope", "received-a", command).block());
        var original = copy(cards.get("card-a"), Card.class);
        auditFailure.set(false);
        var recovered = service.link(manager, "scope", "received-a", command).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(cards.get("card-a").getReceivedLinks()).isEqualTo(original.getReceivedLinks());
        assertThat(cards.get("card-a").getSpec()).isEqualTo(original.getSpec());
        assertThat(events.get(original.getPendingAudit().id())).isEqualTo(original.getPendingAudit());
        assertThat(service.link(operator, "scope", "received-a", command).block().cardVersion()).isEqualTo(recovered.cardVersion());
        assertThat(events.values()).filteredOn(event -> event.action().equals("LINK_RECEIVED")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"before", "after"})
    void unknownCardWritePausesOnlyCardAndSameRequestRecoversAfterIndexRebuild(String position) {
        var command = command("card-a", "received-a", null);
        var attempts = new AtomicInteger();
        when(client.update(any(Card.class))).thenAnswer(call -> Mono.defer(() -> {
            Card value = call.getArgument(0);
            if (attempts.incrementAndGet() == 1) {
                if (position.equals("after")) { persistCard(value); }
                return Mono.error(new IllegalStateException("unknown storage result"));
            }
            return Mono.just(persistCard(value));
        }));
        assertStatus(503, () -> service.link(operator, "scope", "received-a", command).block());
        assertThat(cards.get("card-a").currentReceivedIds().contains("received-a")).isEqualTo(position.equals("after"));
        assertThat(receipts.status(operator, "scope", "received-a").block().number()).isEqualTo("R-000001");
        assertStatus(503, () -> service.link(operator, "scope", "received-a", command).block());
        var rebuilt = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance()); rebuilt.indexesReady();
        var resumed = new ReceivedCardService(client, callsigns, rebuilt, receivedOperations, audit, links);
        assertThat(resumed.link(operator, "scope", "received-a", command).block().current()).isTrue();
        assertThat(cards.get("card-a").getReceivedLinks()).hasSize(1);
        assertThat(cards).hasSize(2);
    }

    @Test
    void indexFailuresAndContradictionsNeverBecomeAnUnlinkedResult() {
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("index unavailable")));
        assertStatus(503, () -> service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block());
        assertStatus(503, () -> service.forReceived(operator, "scope", "received-a").block());
        var duplicate = new Card.ReceivedLink(UUID.randomUUID().toString(), "received-a", "R-000001", 1L, 4L, null, "operator", AT, null);
        cards.get("card-a").setReceivedLinks(List.of(duplicate, duplicate));
        cards.get("card-b").setReceivedLinks(List.of(duplicate));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.fromIterable(cards.values()));
        assertStatus(503, () -> links.forReceived("scope", "received-a", true).block());
    }

    @Test
    void repeatedPairRejectedWithoutPausingTheCardGate() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        var currentQuery = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
            .andQuery(equal("currentReceivedIds", "received-a")).build();
        when(client.listAll(eq(Card.class), eq(currentQuery), any(Sort.class))).thenReturn(Flux.empty());
        assertStatus(409, () -> service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block());
        assertThat(cards.get("card-a").getReceivedLinks()).hasSize(1);
        assertThat(cardOperations.run(() -> Mono.just("available")).block()).isEqualTo("available");
    }

    @Test
    void unlinkAuditRetryKeepsTheOriginalReleaseOfTheRelationship() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        var command = new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), cards.get("card-a").getMetadata().getVersion(), "原更正原因");
        auditFailure.set(true);
        assertStatus(503, () -> service.unlink(manager, "scope", "received-a", "card-a", command).block());
        var pending = cards.get("card-a").getPendingAudit();
        var original = cards.get("card-a").getReceivedLinks().getFirst().unlink();
        assertThat(cards.get("card-a").currentReceivedIds()).isEmpty();
        auditFailure.set(false);
        assertThat(service.unlink(manager, "scope", "received-a", "card-a", command).block().current()).isFalse();
        assertThat(cards.get("card-a").getReceivedLinks().getFirst().unlink()).isEqualTo(original);
        assertThat(events.get(pending.id())).isEqualTo(pending);
        assertStatus(409, () -> service.unlink(manager, "scope", "received-a", "card-a",
            new ReceivedCardModels.Unlink(command.requestId(), command.cardVersion(), "改掉已执行原因")).block());
    }

    @Test
    void candidateSearchUsesExactSnapshotSubjectTypeAndInstanceBeforePagingAndExposesDifferences() {
        var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
            .andQuery(equal("voided", "false")).andQuery(equal("spec.released", "false")).andQuery(equal("spec.deleted", "false"))
            .andQuery(equal("auditPending", "false")).andQuery(equal("preissuedBlank", "false"))
            .andQuery(equal("type", "EYEBALL_ONLINE"))
            .andQuery(equal("snapshotCallSubjects", "BG1ABC")).andQuery(equal("metadata.name", "card-a"))
            .andQuery(or(contains("metadata.name", "1ab"), contains("counterpartCallSubjectSearch", "1AB"))).build();
        when(client.listBy(eq(Card.class), eq(expected), any(PageRequest.class)))
            .thenAnswer(call -> {
                assertThat(((PageRequest) call.getArgument(2)).getSort()).isEqualTo(Sort.by(
                    Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")));
                return Mono.just(new ListResult<>(2, 5, 6, List.of(cards.get("card-a"))));
            });
        var result = service.candidates(operator, "scope", "received-a", 2, 5,
            Card.Type.EYEBALL_ONLINE, " bg1abc/p ", "card-a", " 1aB ").block();
        assertThat(result.total()).isEqualTo(6);
        assertThat(result.items()).singleElement().satisfies(candidate -> {
            assertThat(candidate.calls()).containsExactly("BG1ABC/P");
            assertThat(candidate.differences()).isEmpty(); assertThat(candidate.reasonRequired()).isFalse();
        });
        when(client.listBy(eq(Card.class), eq(expected), any(PageRequest.class))).thenReturn(Mono.empty());
        assertStatus(503, () -> service.candidates(operator, "scope", "received-a", 2, 5,
            Card.Type.EYEBALL_ONLINE, "BG1ABC/P", "card-a", "1AB").block());
        assertStatus(400, () -> service.candidates(operator, "scope", "received-a", 1, 20,
            null, null, null, "a".repeat(254)).block());
        assertStatus(400, () -> service.candidates(operator, "scope", "received-a", 1, 20,
            null, null, null, "ABC\0BG").block());
        auditFailure.set(true);
        assertStatus(503, () -> service.forCard(operator, "scope", "card-a").block());
    }

    @Test
    void candidatePaginationExcludesAllAlreadyLinkedCardsByTheirNames() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        service.link(operator, "scope", "received-b", command("card-a", "received-b", null)).block();
        service.link(operator, "scope", "received-a", command("card-b", "received-a", null)).block();
        cards.put("card-c", card("card-c", "BG1ABC/P"));
        var query = ListOptions.builder().andQuery(equal("spec.callsignId", "scope"))
            .andQuery(equal("voided", "false")).andQuery(equal("spec.released", "false"))
            .andQuery(equal("spec.deleted", "false")).andQuery(equal("auditPending", "false"))
            .andQuery(equal("preissuedBlank", "false"))
            .andQuery(not(in("metadata.name", Set.of("card-a", "card-b")))).build();
        when(client.listBy(eq(Card.class), eq(query), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(cards.get("card-c")))));
        var result = service.candidates(operator, "scope", "received-a", 1, 20, null, null, null, null).block();
        assertThat(result.items()).extracting(ReceivedCardModels.Candidate::cardId).containsExactly("card-c");
        assertThat(result.total()).isEqualTo(1);
    }

    @Test
    void blockedSuperuserCanReadButCannotLinkOrUnlinkEvenWhenPermissionMockWouldAllowIt() {
        service.link(operator, "scope", "received-a", command("card-a", "received-a", null)).block();
        var s = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(s.callsign(), s.ownerUsername(), s.defaultActivityId(), true, true,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), s.ownerAccountCreatedAt(), s.grantGeneration()));
        assertThat(service.forCard(manager, "scope", "card-a").block().items()).hasSize(1);
        assertStatus(403, () -> service.link(manager, "scope", "received-b", command("card-a", "received-b", null)).block());
        assertStatus(403, () -> service.unlink(manager, "scope", "received-a", "card-a",
            new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), cards.get("card-a").getMetadata().getVersion(), "原因")).block());
    }

    private ReceivedCardModels.Link command(String cardId, String receivedId, String reason) {
        return new ReceivedCardModels.Link(UUID.randomUUID().toString(), cardId, cards.get(cardId).getMetadata().getVersion(),
            items.get(receivedId).getMetadata().getVersion(), reason);
    }
    private Card persistCard(Card value) {
        var old = cards.get(value.getMetadata().getName());
        if (!old.getMetadata().getVersion().equals(value.getMetadata().getVersion())) { throw new OptimisticLockingFailureException("stale card"); }
        value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
        cards.put(value.getMetadata().getName(), copy(value, Card.class));
        return copy(value, Card.class);
    }
    private static ReceivedModels.Edit edit(ReceivedItem item, ReceivedItem.Kind kind, String call, String note) {
        return new ReceivedModels.Edit(item.getMetadata().getVersion(), new ReceivedFields(kind, call, "2026-10-28", null, note), List.of());
    }
    private static Card card(String id, String call) {
        var card = new Card(); card.setMetadata(RequestIdentity.metadata(id)); card.getMetadata().setVersion(1L);
        card.setSpec(new Card.Spec("scope", "design", "卡款", List.of(), Card.Stage.CREATION,
            false, false, null, null, "manager", AT, "manager", AT));
        card.setEyeball(new Card.EyeballSnapshot("exchange", new EyeballFields("BI1KBU", call, "2026-10-28", "12:34", null, null), EyeballExchange.Kind.ONLINE, null));
        return card;
    }
    private static ReceivedItem item(String id, long sequence) {
        var item = new ReceivedItem(); item.setMetadata(RequestIdentity.metadata(id)); item.getMetadata().setVersion(4L);
        item.setSpec(new ReceivedItem.Spec("scope", sequence, new ReceivedFields(ReceivedItem.Kind.EYEBALL,
            "BG1ABC/P", "2026-10-28", null, null), "manager", AT, "manager", AT)); return item;
    }
    private static void fields(ReceivedItem item, ReceivedFields fields) {
        var s = item.getSpec(); item.setSpec(new ReceivedItem.Spec(s.callsignId(), s.sequence(), fields,
            s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
    }
    private static ApiModels.InstancePermissions permissions(boolean manage, boolean hiddenCards, boolean audit) {
        return new ApiModels.InstancePermissions(false, false, false, false, true, manage, false, audit, hiddenCards, false, false, false, false);
    }
    private static AuditEvent event(String id, String resource) { return new AuditEvent(id, AT, "operator", "scope", resource, "x", "UPDATE", List.of()); }
    private static <T> T copy(T value, Class<T> type) { return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), type); }
    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
