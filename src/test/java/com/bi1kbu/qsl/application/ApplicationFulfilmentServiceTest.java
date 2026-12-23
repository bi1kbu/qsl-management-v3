package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationFulfilment.ItemState;
import com.bi1kbu.qsl.application.ApplicationFulfilment.ReservedCard;
import com.bi1kbu.qsl.application.ApplicationFulfilmentService.Confirm;
import com.bi1kbu.qsl.application.ApplicationFulfilmentService.EndItem;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.cardbuild.CardBuildTask;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class ApplicationFulfilmentServiceTest {
    private static final String SCOPE = "instance-a";
    private static final String ID = "application-a";
    private static final String A = "design-a";
    private static final String B = "design-b";
    private static final Instant IDENTITY = Instant.parse("2025-01-01T00:00:00Z");
    private static final Instant SUBMITTED = Instant.parse("2026-11-11T23:59:58Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final Actor alice = actor("alice");
    private final Actor bob = actor("bob");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AccessControl access = mock(AccessControl.class);
    private final CardService cards = mock(CardService.class);
    private final StockService stock = mock(StockService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final CardOperations cardGate = new CardOperations(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cardGate);
    private final QsoOperations qsos = new QsoOperations(maintenance);
    private final ApplicationReservations reservations = new ApplicationReservations(client);
    private final ApplicationSubmissionService submissions = new ApplicationSubmissionService(client, operations,
        mock(ApplicationSettingsService.class), mock(ApplicationSelectionReader.class), mock(BureauProposalService.class),
        audit, callsigns, reservations, stock, ApplicationNotificationTestSupport.notifications(), mock(ApplicationEmailVerification.class));
    private final ApplicationSourceChanges sources = new ApplicationSourceChanges(client, operations, submissions, qsos, ApplicationNotificationTestSupport.notifications());
    private final Object storageLock = new Object();
    private final Map<String, CardDesign> designs = new ConcurrentHashMap<>();
    private final Map<String, Card> physicalCards = new ConcurrentHashMap<>();
    private final Map<String, Qso> sourceQsos = new ConcurrentHashMap<>();
    private final Map<String, User> users = new ConcurrentHashMap<>();
    private final Map<String, AuditEvent> events = new ConcurrentHashMap<>();
    private final List<AuditEvent> auditAttempts = new CopyOnWriteArrayList<>();
    private final List<CardApplication> history = new CopyOnWriteArrayList<>();
    private final List<Attempt> attempts = new CopyOnWriteArrayList<>();
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CountDownLatch completed = new CountDownLatch(1);
    private final AtomicBoolean failResultOnce = new AtomicBoolean();
    private final AtomicBoolean failStartOnce = new AtomicBoolean();
    private volatile CardApplication record;
    private volatile boolean runnerRevoked;
    private volatile boolean rejectDesignARead;
    private volatile boolean failActualCardQuery;
    private volatile String failingAuditAction;
    private volatile Runnable afterFirstCard = () -> { };
    private ApplicationFulfilmentService service;

    @BeforeEach
    void storage() {
        cardGate.indexesReady();
        operations.indexesReady();
        qsos.indexesReady();
        record = application();
        designs.put(A, design(A));
        designs.put(B, design(B));
        users.put("alice", user("alice", IDENTITY));
        users.put("bob", user("bob", IDENTITY.plusSeconds(1)));
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            String username = call.getArgument(0);
            return username.equals("alice") && runnerRevoked ? new Actor(username, false, false, false) : actor(username);
        }));
        when(callsigns.requireOperation(any(Actor.class), anyString(), eq(PermissionNode.P03)))
            .thenAnswer(call -> Mono.defer(() -> {
                Actor actor = call.getArgument(0);
                if (!actor.operator() || actor.username().equals("alice") && runnerRevoked) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "原执行人当前已无P03操作权限"));
                }
                var instance = new CallsignInstance();
                instance.setMetadata(RequestIdentity.metadata(call.getArgument(1)));
                return Mono.just(instance);
            }));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            copy(users.get(call.getArgument(1)), User.class)));
        when(client.fetch(eq(CardApplication.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            ID.equals(call.getArgument(1)) ? saved() : null));
        when(client.get(eq(CardApplication.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            assertThat(call.<String>getArgument(1)).isEqualTo(ID);
            return saved();
        }));
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0))));
        when(client.fetch(eq(CardDesign.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            copy(designs.get(call.getArgument(1)), CardDesign.class)));
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            copy(physicalCards.get(call.getArgument(1)), Card.class)));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() ->
            copy(sourceQsos.get(call.getArgument(1)), Qso.class)));
        when(stock.getDesign(any(Actor.class), eq(SCOPE), anyString())).thenAnswer(call -> Mono.defer(() -> {
            String id = call.getArgument(2);
            if (rejectDesignARead && id.equals(A)) {
                return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "历史卡款已隐藏"));
            }
            var design = designs.get(id);
            return design == null ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND))
                : Mono.just(StockModels.DesignView.from(copy(design, CardDesign.class), null, null));
        }));
        when(client.listAll(eq(Card.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                ListOptions actual = call.getArgument(1);
                var all = cardQuery(null);
                var selected = List.of(A, B).stream().filter(id -> actual.equals(cardQuery(id))).findFirst();
                var selectedQso = sourceQsos.keySet().stream().filter(id -> actual.equals(qsoCardQuery(id))).findFirst();
                assertThat(actual.equals(all) || selected.isPresent() || selectedQso.isPresent()).isTrue();
                assertThat((Sort) call.getArgument(2)).isEqualTo(Sort.unsorted());
                if (failActualCardQuery) { return Flux.error(new IllegalStateException("actual card query failed")); }
                return Flux.fromStream(physicalCards.values().stream()
                    .filter(card -> SCOPE.equals(card.getSpec().callsignId()))
                    .filter(card -> selectedQso.isPresent() ? card.currentQsoIds().contains(selectedQso.get())
                        : card.getApplicationSource() != null && ID.equals(card.getApplicationSource().applicationId()))
                    .filter(card -> selected.isEmpty() || selected.get().equals(card.getSpec().cardDesignId()))
                    .map(card -> copy(card, Card.class)));
            }));
        when(client.listAll(eq(CardApplication.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                ListOptions actual = call.getArgument(1);
                String design = List.of(A, B).stream().filter(id -> actual.equals(ListOptions.builder()
                    .andQuery(equal("spec.callsignId", SCOPE)).andQuery(equal("reservedDesignIds", id)).build()))
                    .findFirst().orElseThrow(() -> new AssertionError("Unexpected reservation query"));
                var value = saved();
                return value.reservedDesignIds().contains(design) ? Flux.just(value) : Flux.empty();
            }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            auditAttempts.add(event);
            if (event.action().equals(failingAuditAction)) { return Mono.error(new IllegalStateException("audit unavailable")); }
            events.putIfAbsent(event.id(), event);
            return Mono.empty();
        }));
        when(cards.createReservedWithinOperation(any(Actor.class), eq(SCOPE), any(ReservedCard.class)))
            .thenAnswer(call -> Mono.defer(() -> {
                Actor actor = call.getArgument(0);
                ReservedCard command = call.getArgument(2);
                var current = saved();
                assertThat(current.getFulfilment().runner()).isEqualTo(actor.username());
                assertThat(current.getFulfilment().runnerIdentity()).isEqualTo(IDENTITY);
                assertThat(current.getPendingAudit()).isNull();
                assertThat(command.applicationId()).isEqualTo(ID);
                var allocation = current.getAllocations().stream().filter(item -> item.number() == command.item())
                    .findFirst().orElseThrow();
                assertThat(command.designBusinessRevision()).isEqualTo(current.getFulfilment().designs().stream()
                    .filter(design -> design.cardDesignId().equals(allocation.cardDesignId())).findFirst().orElseThrow().businessRevision());
                attempts.add(new Attempt(actor.username(), command));
                String id = cardId(command.item());
                var existing = physicalCards.get(id);
                if (existing != null) { return Mono.just(CardModels.CardView.from(copy(existing, Card.class), null)); }
                var created = physicalCard(command.item());
                physicalCards.put(id, copy(created, Card.class));
                if (command.item() == 1) { afterFirstCard.run(); }
                return Mono.just(CardModels.CardView.from(created, null));
            }));
        service = newService();
        service.start();
    }

    @AfterEach
    void stop() { service.stop(); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlineApplicationCannotStartWithOfflineOnlyOrAllDisabledUsage(boolean offline) {
        var design = designs.get(A);
        var old = design.getSpec();
        design.setSpec(new CardDesign.Spec(SCOPE, old.name(), new CardDesign.Usages(false, false, offline),
            old.designVersion(), old.enabled(), old.deleted(), old.qsoCapacity(), old.totalQuantity(),
            old.createdBy(), old.createdAt(), old.updatedBy(), old.updatedAt()));
        var original = saved();

        assertThatThrownBy(() -> confirm(alice, Map.of(A, 5L, B, 5L)))
            .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT))
            .hasMessageContaining("预占卡款当前不可办理");

        assertThat(saved().getFulfilment()).isNull();
        assertThat(saved().getAllocations()).isEqualTo(original.getAllocations());
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
        assertThat(physicalCards).isEmpty();
    }

    @Test
    void onlineApplicationCanCompleteWhenQslAndOfflineUsagesAreDisabled() throws Exception {
        designs.values().forEach(design -> {
            var old = design.getSpec();
            design.setSpec(new CardDesign.Spec(SCOPE, old.name(), new CardDesign.Usages(false, true, false),
                old.designVersion(), old.enabled(), old.deleted(), old.qsoCapacity(), old.totalQuantity(),
                old.createdBy(), old.createdAt(), old.updatedBy(), old.updatedAt()));
        });

        confirm(alice, Map.of(A, 5L, B, 5L));
        await(completed);

        assertThat(saved().getState()).isEqualTo(CardApplication.State.COMPLETED);
        assertThat(saved().getItemResults()).extracting(ApplicationFulfilment.Result::number).containsExactly(1, 2);
        assertThat(physicalCards).hasSize(2);
    }

    @Test
    void confirmationPersistsOriginalIdentityAndEveryResultBeforeAnotherOperatorContinues() throws Exception {
        var original = saved();
        // Revoke between items; stopping the executor from its own callback waits for itself.
        afterFirstCard = () -> runnerRevoked = true;

        confirm(alice, Map.of(A, 5L, B, 5L));
        await(paused);

        var interrupted = saved();
        var run = interrupted.getFulfilment();
        assertThat(run.runner()).isEqualTo("alice");
        assertThat(run.runnerIdentity()).isEqualTo(IDENTITY);
        assertThat(run.startedAt()).isNotNull();
        assertThat(interrupted.getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(interrupted.getItemResults()).singleElement().satisfies(result -> {
            assertThat(result.number()).isEqualTo(1);
            assertThat(result.cardId()).isEqualTo(cardId(1));
            assertThat(result.actor()).isEqualTo("alice");
        });
        assertThat(history).anySatisfy(value -> {
            assertThat(value.getFulfilment()).isNotNull();
            assertThat(value.getPendingAudit()).isNotNull();
            assertThat(value.getPendingAudit().action()).isEqualTo("START_APPLICATION_BUILD");
            assertThat(value.getItemResults()).isEmpty();
        });
        restart();
        runnerRevoked = false;

        confirm(bob, Map.of(B, 5L));
        await(completed);

        var finished = saved();
        assertThat(finished.getState()).isEqualTo(CardApplication.State.COMPLETED);
        assertThat(finished.getFulfilment().runner()).isEqualTo("alice");
        assertThat(finished.getFulfilment().runnerIdentity()).isEqualTo(IDENTITY);
        assertThat(finished.getFulfilment().startedAt()).isEqualTo(run.startedAt());
        assertThat(finished.getSpec()).isEqualTo(original.getSpec());
        assertThat(finished.getDecisions()).isEqualTo(original.getDecisions());
        assertThat(finished.getItemResults()).extracting(ApplicationFulfilment.Result::number).containsExactly(1, 2);
        assertThat(attempts).extracting(Attempt::actor).containsExactly("alice", "alice");
        assertThat(physicalCards).hasSize(2);
        assertThat(events.values()).anySatisfy(event -> {
            assertThat(event.action()).isEqualTo("CONTINUE_APPLICATION_BUILD");
            assertThat(event.actor()).isEqualTo("bob");
        });
    }

    @Test
    void aSavedCardSurvivesResultWriteFailureAndHiddenDesignWithoutBeingCreatedAgain() throws Exception {
        failResultOnce.set(true);
        confirm(alice, Map.of(A, 5L, B, 5L));
        await(paused);
        assertThat(saved().getItemResults()).isEmpty();
        assertThat(physicalCards).containsOnlyKeys(cardId(1));
        var originalCard = copy(physicalCards.get(cardId(1)), Card.class);
        var priorRun = saved().getFulfilment();
        var old = designs.get(A).getSpec();
        designs.get(A).setSpec(new CardDesign.Spec(SCOPE, old.name(), old.usages(), old.designVersion(), false, true,
            old.qsoCapacity(), old.totalQuantity(), old.createdBy(), old.createdAt(), old.updatedBy(), old.updatedAt()));
        designs.get(A).setBusinessRevision("changed-hidden-design");
        rejectDesignARead = true;
        restart();

        confirm(bob, Map.of(B, 5L));
        await(completed);

        assertThat(saved().getItemResults()).extracting(ApplicationFulfilment.Result::number).containsExactly(1, 2);
        assertThat(attempts).extracting(value -> value.command().item()).containsExactly(1, 1, 2);
        assertThat(attempts.get(1).command()).isEqualTo(attempts.getFirst().command());
        assertThat(attempts).extracting(Attempt::actor).containsOnly("alice");
        assertThat(physicalCards).hasSize(2);
        assertThat(physicalCards.get(cardId(1)).getSpec()).isEqualTo(originalCard.getSpec());
        assertThat(saved().getFulfilment().runnerIdentity()).isEqualTo(priorRun.runnerIdentity());
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission", "replacement"})
    void originalAccountRoleLossOrRecreationPausesAfterTheLastCommittedItem(String change) throws Exception {
        afterFirstCard = () -> {
            if (change.equals("permission")) { runnerRevoked = true; }
            else { users.put("alice", user("alice", IDENTITY.plusSeconds(1))); }
        };
        confirm(alice, Map.of(A, 5L, B, 5L));
        await(paused);

        var halted = saved();
        assertThat(halted.getItemResults()).extracting(ApplicationFulfilment.Result::number).containsExactly(1);
        assertThat(halted.getFulfilment().state()).isEqualTo(ApplicationFulfilment.State.PAUSED);
        assertThat(halted.getFulfilment().runner()).isEqualTo("alice");
        assertThat(halted.getFulfilment().runnerIdentity()).isEqualTo(IDENTITY);
        assertThat(physicalCards).containsOnlyKeys(cardId(1));
        restart();

        assertStatus(change.equals("permission") ? 403 : 409, () -> confirm(bob, Map.of(B, 5L)));

        assertThat(attempts).hasSize(1);
        assertThat(saved().getFulfilment().runner()).isEqualTo("alice");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    void endingAnUncreatedItemRequiresANonblankReason(String reason) {
        startedPreviously();
        var before = saved();

        assertStatus(400, () -> end(bob, 1L, reason));

        assertThat(saved().getMetadata().getVersion()).isEqualTo(before.getMetadata().getVersion());
        assertThat(saved().getItemResults()).isEmpty();
        assertThat(saved().getPendingEnd()).isNull();
        assertThat(remaining(A)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "soft-deleted", "released", "voided"})
    void noHistoricalPhysicalCardCanBeEndedToReleaseItsReservation(String state) {
        startedPreviously();
        var card = physicalCard(1);
        if (state.equals("soft-deleted")) { card.setSpec(card.getSpec().deletedBy("manager", SUBMITTED)); }
        if (state.equals("released")) { card.setSpec(card.getSpec().releasedBy("manager", SUBMITTED)); }
        if (state.equals("voided")) { card.setVoiding(new Card.Voiding(1L, "历史作废", "manager", SUBMITTED)); }
        physicalCards.put(cardId(1), card);

        assertStatus(409, () -> end(bob, 1L, "不再办理"));

        assertThat(saved().getItemResults()).isEmpty();
        assertThat(saved().getPendingEnd()).isNull();
        assertThat(physicalCards).containsOnlyKeys(cardId(1));
    }

    @Test
    void failedEndAuditKeepsTheQuotaUntilAnotherAttemptCompletesTheOriginalDecision() {
        startedPreviously();
        failingAuditAction = "END_APPLICATION_ITEM";

        assertStatus(503, () -> end(bob, 1L, "卡款不再适用"));

        var pending = saved();
        var ending = pending.getPendingEnd();
        var originalAudit = pending.getPendingAudit();
        assertThat(ending.number()).isEqualTo(1);
        assertThat(ending.actor()).isEqualTo("bob");
        assertThat(pending.getItemResults()).isEmpty();
        assertThat(remaining(A)).isEqualTo(1);
        assertThat(remaining(B)).isEqualTo(1);
        failingAuditAction = null;

        end(bob, 1L, "卡款不再适用");

        var finished = saved();
        assertThat(finished.getPendingEnd()).isNull();
        assertThat(finished.getPendingAudit()).isNull();
        assertThat(finished.getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(finished.getItemResults()).containsExactly(new ApplicationFulfilment.Result(1, ItemState.ENDED,
            null, ending.reason(), ending.actor(), ending.at()));
        assertThat(events.get(originalAudit.id())).isEqualTo(originalAudit);
        assertThat(auditAttempts.stream().filter(event -> event.id().equals(originalAudit.id())).toList())
            .containsExactly(originalAudit, originalAudit);
        assertThat(events.values()).filteredOn(event -> event.action().equals("END_APPLICATION_ITEM")).hasSize(1);
        assertThat(remaining(A)).isZero();
        assertThat(remaining(B)).isEqualTo(1);
        verify(cards, never()).createReservedWithinOperation(any(Actor.class), anyString(), any(ReservedCard.class));
    }

    @Test
    void aCurrentP03OperatorCanFinishAnUncreatedItemWhenTheOriginalRunnerHasLostPermission() {
        startedPreviously();
        var value = saved();
        value.setPendingAudit(new AuditEvent("old-pause", SUBMITTED, "alice", SCOPE, "CardApplication", ID,
            "PAUSE_APPLICATION_BUILD", List.of()));
        store(value);
        runnerRevoked = true;

        end(bob, 1L, "原执行人无法继续，结束此项");

        assertThat(saved().getItemResults()).singleElement().satisfies(result -> {
            assertThat(result.state()).isEqualTo(ItemState.ENDED);
            assertThat(result.actor()).isEqualTo("bob");
        });
        assertThat(saved().getFulfilment().runner()).isEqualTo("alice");
        assertThat(events).containsKey("old-pause");
        assertThat(remaining(A)).isZero();
        assertThat(remaining(B)).isEqualTo(1);
    }

    @Test
    void anActualCardQueryFailureCannotBecomePermissionToEndAnItem() {
        startedPreviously();
        failActualCardQuery = true;

        assertThatThrownBy(() -> end(bob, 1L, "结束此项")).hasMessageContaining("actual card query failed");

        assertThat(saved().getPendingEnd()).isNull();
        assertThat(saved().getItemResults()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "soft-deleted", "released", "voided"})
    void previewRecognizesPhysicalCardHistoryWithoutInventingAnExecutionSession(String state) {
        var card = physicalCard(1);
        if (state.equals("soft-deleted")) { card.setSpec(card.getSpec().deletedBy("manager", SUBMITTED)); }
        if (state.equals("released")) { card.setSpec(card.getSpec().releasedBy("manager", SUBMITTED)); }
        if (state.equals("voided")) { card.setVoiding(new Card.Voiding(1L, "历史作废", "manager", SUBMITTED)); }
        physicalCards.put(cardId(1), card);

        var preview = service.preview(bob, SCOPE, ID).block(TIMEOUT);

        assertThat(preview.hasCreatedCards()).isTrue();
        assertThat(preview.state()).isNull();
        assertThat(preview.runner()).isNull();
        assertThat(preview.startedAt()).isNull();
        assertThat(preview.designs()).extracting(StockModels.DesignView::cardDesignId).containsExactly(B);
        assertThat(saved().getFulfilment()).isNull();
        assertThat(history).isEmpty();
        verify(client, times(1)).listAll(eq(Card.class), eq(cardQuery(null)), eq(Sort.unsorted()));
    }

    @Test
    void aCreatedResultWithoutAnActualCardBlocksPreviewAndConfirmation() {
        var value = saved();
        value.setItemResults(List.of(new ApplicationFulfilment.Result(1, ItemState.CREATED, cardId(1), null, null, null)));
        store(value);

        assertThatThrownBy(() -> service.preview(bob, SCOPE, ID).block(TIMEOUT))
            .hasMessageContaining("已创建结果缺少对应真实卡片");
        assertThatThrownBy(() -> confirm(alice, Map.of(A, 5L, B, 5L)))
            .hasMessageContaining("已创建结果缺少对应真实卡片");

        assertThat(saved().getFulfilment()).isNull();
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "application"})
    void cardsFromAnotherInstanceOrApplicationDoNotDeclarePhysicalHistory(String other) {
        var card = physicalCard(1);
        if (other.equals("instance")) {
            var old = card.getSpec();
            card.setSpec(new Card.Spec("instance-b", old.cardDesignId(), old.designName(), old.qsoSnapshots(),
                old.stage(), old.released(), old.deleted(), old.release(), old.deletion(), old.createdBy(), old.createdAt(),
                old.updatedBy(), old.updatedAt()));
        } else {
            var source = card.getApplicationSource();
            card.setApplicationSource(new Card.ApplicationSource("application-b", source.commandId(), source.item()));
        }
        physicalCards.put(cardId(1), card);

        var preview = service.preview(bob, SCOPE, ID).block(TIMEOUT);

        assertThat(preview.hasCreatedCards()).isFalse();
        assertThat(preview.designs()).extracting(StockModels.DesignView::cardDesignId).containsExactlyInAnyOrder(A, B);
        verify(client, times(1)).listAll(eq(Card.class), eq(cardQuery(null)), eq(Sort.unsorted()));
    }

    @Test
    void failedPhysicalCardReadCannotDisplayAnUnstartedApplication() {
        failActualCardQuery = true;

        assertThatThrownBy(() -> service.preview(bob, SCOPE, ID).block(TIMEOUT))
            .hasMessageContaining("actual card query failed");

        assertThat(history).isEmpty();
    }

    @Test
    void completedPhysicalResultsKeepUnknownExecutionIdentityAndTime() {
        physicalCards.put(cardId(1), physicalCard(1));
        physicalCards.put(cardId(2), physicalCard(2));
        var value = saved();
        value.setItemResults(List.of(
            new ApplicationFulfilment.Result(1, ItemState.CREATED, cardId(1), null, null, null),
            new ApplicationFulfilment.Result(2, ItemState.CREATED, cardId(2), null, null, null)));
        value.setState(CardApplication.State.COMPLETED);
        store(value);

        var preview = service.preview(bob, SCOPE, ID).block(TIMEOUT);

        assertThat(preview.application().state()).isEqualTo(CardApplication.State.COMPLETED);
        assertThat(preview.hasCreatedCards()).isTrue();
        assertThat(preview.state()).isNull();
        assertThat(preview.runner()).isNull();
        assertThat(preview.startedAt()).isNull();
        assertThat(preview.items()).allSatisfy(item -> {
            assertThat(item.result().actor()).isNull();
            assertThat(item.result().at()).isNull();
        });
        assertThat(preview.designs()).isEmpty();
        assertThat(history).isEmpty();
    }

    @Test
    void partialPhysicalResultsContinueWithARealNewExecutionSessionWithoutRecreatingCards() throws Exception {
        physicalCards.put(cardId(1), physicalCard(1));
        var value = saved();
        var existing = new ApplicationFulfilment.Result(1, ItemState.CREATED, cardId(1), null, null, null);
        value.setItemResults(List.of(existing));
        store(value);

        confirm(alice, Map.of(B, 5L));
        await(completed);

        var finished = saved();
        assertThat(finished.getState()).isEqualTo(CardApplication.State.COMPLETED);
        assertThat(finished.getFulfilment().runner()).isEqualTo("alice");
        assertThat(finished.getFulfilment().runnerIdentity()).isEqualTo(IDENTITY);
        assertThat(finished.getFulfilment().startedAt()).isNotNull();
        assertThat(finished.getItemResults().getFirst()).isEqualTo(existing);
        assertThat(attempts).extracting(attempt -> attempt.command().item()).containsExactly(2);
        assertThat(physicalCards).hasSize(2);
    }

    @Test
    void restartDoesNotAutomaticallyExecutePersistedRunningWork() {
        startedPreviously();
        var value = saved();
        value.setFulfilment(value.getFulfilment().status(ApplicationFulfilment.State.RUNNING, "old-process", null));
        store(value);
        var version = saved().getMetadata().getVersion();
        restart();

        var preview = service.preview(bob, SCOPE, ID).block(TIMEOUT);

        assertThat(preview.state()).isEqualTo(ApplicationFulfilment.State.PAUSED);
        assertThat(preview.reason()).contains("进程中断");
        assertThat(saved().getFulfilment().state()).isEqualTo(ApplicationFulfilment.State.RUNNING);
        assertThat(saved().getMetadata().getVersion()).isEqualTo(version);
        verify(cards, after(150).never()).createReservedWithinOperation(any(Actor.class), anyString(), any(ReservedCard.class));
        assertThat(physicalCards).isEmpty();
    }

    @Test
    void currentPermissionAndScopeAreCheckedBeforeConfirmationOrEnding() {
        startedPreviously();
        var denied = new Actor("reader", false, false, false);

        assertStatus(403, () -> service.confirm(denied, SCOPE, ID,
            new Confirm(saved().getMetadata().getVersion(), Map.of(A, 5L, B, 5L))).block(TIMEOUT));
        assertStatus(403, () -> service.endItem(denied, SCOPE, ID,
            new EndItem(saved().getMetadata().getVersion(), 1L, "结束")).block(TIMEOUT));
        assertStatus(404, () -> service.confirm(bob, "other-instance", ID,
            new Confirm(saved().getMetadata().getVersion(), Map.of(A, 5L, B, 5L))).block(TIMEOUT));
        assertStatus(404, () -> service.endItem(bob, "other-instance", ID,
            new EndItem(saved().getMetadata().getVersion(), 1L, "结束")).block(TIMEOUT));
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @Test
    void firstQslPreviewRegroupsWithoutSavingOrReleasingReservations() {
        qslApplication(3, 2);
        var original = saved();

        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);

        assertThat(preview.reservationPlan()).isEqualTo(new ApplicationFulfilmentService.ReservationPlan(3, 2));
        assertThat(preview.items()).extracting(item -> item.plan().number()).containsExactly(4, 5);
        assertThat(preview.items()).extracting(item -> item.plan().qsos().size()).containsExactly(2, 1);
        assertThat(saved().getAllocations()).isEqualTo(original.getAllocations());
        assertThat(saved().getMetadata().getVersion()).isEqualTo(original.getMetadata().getVersion());
        assertThat(saved().getFulfilment()).isNull();
        assertThat(history).isEmpty();
        assertThat(remaining(A)).isEqualTo(3);
        verify(client, times(1)).listAll(eq(Card.class), eq(cardQuery(null)), eq(Sort.unsorted()));
    }

    @Test
    void firstQslConfirmationSavesReducedReservationsWithTheRunBeforeCreatingCards() throws Exception {
        qslApplication(3, 2);
        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);

        service.confirm(alice, SCOPE, ID, new Confirm(preview.application().version(), Map.of(A, 5L))).block(TIMEOUT);
        await(completed);

        assertThat(saved().getAllocations()).isEqualTo(preview.items().stream().map(ApplicationFulfilmentService.Item::plan).toList());
        assertThat(history.getFirst()).satisfies(first -> {
            assertThat(first.getAllocations()).extracting(ApplicationAllocation::number).containsExactly(4, 5);
            assertThat(first.getFulfilment().state()).isEqualTo(ApplicationFulfilment.State.RUNNING);
            assertThat(first.getPendingAudit().action()).isEqualTo("START_APPLICATION_BUILD");
            assertThat(first.getItemResults()).isEmpty();
        });
        assertThat(history).allSatisfy(value -> assertThat(value.getFulfilment()).isNotNull());
        assertThat(attempts).extracting(attempt -> attempt.command().item()).containsExactly(4, 5);
        assertThat(physicalCards).hasSize(2);
        assertThat(remaining(A)).isZero();
    }

    @Test
    void partialQslHistoryKeepsItsCardCommandAndResultWhileOnlyRemainingQsosRegroup() throws Exception {
        qslApplication(3, 3);
        var existingCard = physicalCard(1);
        physicalCards.put(cardId(1), existingCard);
        var value = saved();
        var originalAllocation = value.getAllocations().getFirst();
        var existingResult = new ApplicationFulfilment.Result(1, ItemState.CREATED, cardId(1), null, null, null);
        value.setItemResults(List.of(existingResult));
        store(value);
        sourceQsos.get("qso-1").setBusinessRevision("changed-after-creation");

        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);
        assertThat(preview.reservationPlan()).isEqualTo(new ApplicationFulfilmentService.ReservationPlan(2, 1));
        assertThat(preview.items()).extracting(item -> item.plan().number()).containsExactly(1, 4);
        assertThat(preview.items().getFirst().plan()).isEqualTo(originalAllocation);
        assertThat(remaining(A)).isEqualTo(2);
        confirm(alice, Map.of(A, 5L));
        await(completed);

        assertThat(saved().getAllocations().getFirst()).isEqualTo(originalAllocation);
        assertThat(saved().getItemResults().getFirst()).isEqualTo(existingResult);
        assertThat(physicalCards.get(existingResult.cardId()).getSpec()).isEqualTo(existingCard.getSpec());
        assertThat(physicalCards.get(existingResult.cardId()).getApplicationSource()).isEqualTo(existingCard.getApplicationSource());
        assertThat(attempts).extracting(attempt -> attempt.command().item()).containsExactly(4);
        assertThat(physicalCards).hasSize(2);
        verify(client, never()).fetch(Qso.class, "qso-1");
    }

    @Test
    void anUnchangedOrdinaryQslPlanRetainsItsNumbersAndCommands() throws Exception {
        qslApplication(2, 1);
        var original = saved().getAllocations();
        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);
        assertThat(preview.items().stream().map(ApplicationFulfilmentService.Item::plan).toList()).isEqualTo(original);
        assertThat(preview.reservationPlan()).isEqualTo(new ApplicationFulfilmentService.ReservationPlan(2, 2));

        confirm(alice, Map.of(A, 5L));
        await(completed);

        assertThat(saved().getAllocations()).isEqualTo(original);
        assertThat(attempts).extracting(attempt -> attempt.command().item()).containsExactly(1, 2);
    }

    @Test
    void aSavedRunContinuesItsOriginalQslGroupsEvenWhenCurrentCapacityAllowsCombining() throws Exception {
        qslApplication(3, 2);
        startedPreviously();
        var original = saved().getAllocations();

        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);
        assertThat(preview.reservationPlan()).isNull();
        assertThat(preview.items().stream().map(ApplicationFulfilmentService.Item::plan).toList()).isEqualTo(original);
        confirm(bob, Map.of(A, 5L));
        await(completed);

        assertThat(saved().getAllocations()).isEqualTo(original);
        assertThat(attempts).extracting(attempt -> attempt.command().item()).containsExactly(1, 2, 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "REJECTED"})
    void terminalQslViewsNeverRegroup(String state) {
        qslApplication(3, 2);
        var value = saved();
        value.setState(CardApplication.State.valueOf(state));
        store(value);

        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);

        assertThat(preview.reservationPlan()).isNull();
        assertThat(preview.items().stream().map(ApplicationFulfilmentService.Item::plan).toList()).isEqualTo(value.getAllocations());
        assertThat(history).isEmpty();
    }

    @Test
    void staleDesignConfirmationCannotApplyThePreviewedReduction() {
        qslApplication(3, 2);
        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);
        designs.get(A).getMetadata().setVersion(6L);

        assertStatus(409, () -> service.confirm(alice, SCOPE, ID,
            new Confirm(preview.application().version(), Map.of(A, 5L))).block(TIMEOUT));

        assertThat(saved().getAllocations()).hasSize(3);
        assertThat(saved().getFulfilment()).isNull();
        assertThat(remaining(A)).isEqualTo(3);
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"application-version", "missing-design", "extra-design"})
    void firstQslConfirmationRequiresThePreviewedApplicationAndExactlyItsPendingDesigns(String change) {
        qslApplication(3, 2);
        var preview = service.preview(alice, SCOPE, ID).block(TIMEOUT);
        Map<String, Long> versions = change.equals("missing-design") ? Map.of()
            : change.equals("extra-design") ? Map.of(A, 5L, B, 5L) : Map.of(A, 5L);
        if (change.equals("application-version")) {
            var value = saved();
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            store(value);
        }

        assertStatus(409, () -> service.confirm(alice, SCOPE, ID,
            new Confirm(preview.application().version(), versions)).block(TIMEOUT));

        assertThat(saved().getAllocations()).hasSize(3);
        assertThat(saved().getFulfilment()).isNull();
        assertThat(remaining(A)).isEqualTo(3);
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @Test
    void orphanedQslCreatedResultsBlockBeforeAnyAutomaticSourceRejection() {
        qslApplication(2, 1);
        var value = saved();
        value.setItemResults(List.of(new ApplicationFulfilment.Result(1, ItemState.CREATED, cardId(1), null, null, null)));
        store(value);
        sourceQsos.get("qso-1").setDeleted(true);

        assertThatThrownBy(() -> confirm(alice, Map.of(A, 5L)))
            .hasMessageContaining("已创建结果缺少对应真实卡片");

        assertThat(saved().getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(saved().getDecisions()).isEqualTo(value.getDecisions());
        assertThat(saved().getItemResults()).isEqualTo(value.getItemResults());
        assertThat(saved().getFulfilment()).isNull();
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
        verify(client, never()).fetch(eq(Qso.class), anyString());
    }

    @Test
    void failedFirstConfirmationLeavesBothOriginalReservationsAndNoRun() {
        qslApplication(3, 2);
        failStartOnce.set(true);

        assertStatus(409, () -> confirm(alice, Map.of(A, 5L)));

        assertThat(saved().getAllocations()).hasSize(3);
        assertThat(saved().getFulfilment()).isNull();
        assertThat(remaining(A)).isEqualTo(3);
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"revision", "deleted", "suppressed", "audit", "occupied"})
    void partialQslSourcesAreRevalidatedWithoutRejectingTheAlreadyCreatedWholeApplication(String change) {
        qslApplication(3, 2);
        var firstCard = physicalCard(1);
        physicalCards.put(cardId(1), firstCard);
        var value = saved();
        value.setItemResults(List.of(new ApplicationFulfilment.Result(1, ItemState.CREATED, cardId(1), null, null, null)));
        store(value);
        var qso = sourceQsos.get("qso-2");
        switch (change) {
            case "revision" -> qso.setBusinessRevision("changed");
            case "deleted" -> qso.setDeleted(true);
            case "suppressed" -> qso.setCardSuppressed(true);
            case "audit" -> qso.setPendingAudit(new AuditEvent("pending-qso", SUBMITTED, "operator", SCOPE,
                "Qso", "qso-2", "UPDATE", List.of()));
            case "occupied" -> {
                var otherCard = physicalCard(2);
                otherCard.setApplicationSource(null);
                physicalCards.put("unrelated-card", otherCard);
            }
            default -> throw new AssertionError(change);
        }

        assertStatus(409, () -> confirm(alice, Map.of(A, 5L)));

        assertThat(saved().getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(saved().getFulfilment()).isNull();
        assertThat(saved().getAllocations()).isEqualTo(value.getAllocations());
        assertThat(saved().getItemResults()).isEqualTo(value.getItemResults());
        assertThat(remaining(A)).isEqualTo(2);
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @Test
    void physicalHistoryWithoutAResultCannotBeReplayedUnderAnInventedNewRunner() {
        physicalCards.put(cardId(1), physicalCard(1));

        assertThatThrownBy(() -> confirm(alice, Map.of(B, 5L)))
            .hasMessageContaining("既有卡片结果待核对");

        assertThat(saved().getFulfilment()).isNull();
        assertThat(history).isEmpty();
        assertThat(attempts).isEmpty();
    }

    private void qslApplication(int count, long capacity) {
        var value = saved();
        var old = value.getSpec();
        var selections = new ArrayList<CardApplication.Selection>();
        var allocations = new ArrayList<ApplicationAllocation>();
        for (int number = 1; number <= count; number++) {
            String id = "qso-" + number;
            var fields = new QsoFields(LocalDate.of(2026, 11, number), "120000", "BI1ABC/P", "BG1ABC/QRP",
                "SSB", "20m", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
            var qso = new Qso();
            qso.setMetadata(RequestIdentity.metadata(id));
            qso.setSpec(new Qso.Spec(SCOPE, "activity", fields, "operator", SUBMITTED, "operator", SUBMITTED));
            qso.setBusinessRevision(id + "-revision");
            sourceQsos.put(id, qso);
            var snapshot = PublicQsoFields.from(fields);
            selections.add(new CardApplication.Selection(id, qso.getBusinessRevision(), snapshot, A, "申请卡款", "v1"));
            allocations.add(new ApplicationAllocation(number, A, List.of(new CardBuildTask.QsoHint(id,
                qso.getBusinessRevision(), snapshot.stationCallsign(), snapshot.call(), snapshot.qsoDate(),
                snapshot.timeOn(), snapshot.mode(), snapshot.band(), snapshot.freq()))));
        }
        value.setSpec(new CardApplication.Spec(SCOPE, CardApplication.Kind.QSL, old.stationCallsign(), old.call(),
            old.submittedAt(), selections, old.delivery(), old.email(), old.message(), old.submissionDigest()));
        value.setAllocations(allocations);
        store(value);
        var design = designs.get(A);
        var original = design.getSpec();
        design.setSpec(new CardDesign.Spec(SCOPE, original.name(), new CardDesign.Usages(true, false, false), original.designVersion(),
            true, false, capacity, count, original.createdBy(), original.createdAt(), original.updatedBy(), original.updatedAt()));
    }

    private ApplicationFulfilmentService newService() {
        return new ApplicationFulfilmentService(client, operations, callsigns, access, submissions, sources, qsos, stock, cards, audit, ApplicationNotificationTestSupport.notifications());
    }

    private void restart() {
        service.stop();
        service = newService();
        service.start();
    }

    private ApplicationFulfilmentService.View confirm(Actor actor, Map<String, Long> versions) {
        return service.confirm(actor, SCOPE, ID, new Confirm(saved().getMetadata().getVersion(), versions)).block(TIMEOUT);
    }

    private ApplicationFulfilmentService.View end(Actor actor, Long number, String reason) {
        return service.endItem(actor, SCOPE, ID, new EndItem(saved().getMetadata().getVersion(), number, reason)).block(TIMEOUT);
    }

    private long remaining(String design) {
        return operations.run(() -> reservations.remaining(SCOPE, design)).block(TIMEOUT);
    }

    private void startedPreviously() {
        var value = saved();
        value.setFulfilment(new ApplicationFulfilment.Run("alice", IDENTITY, SUBMITTED.plusSeconds(60),
            List.of(new ApplicationFulfilment.Design(A, A + "-revision"), new ApplicationFulfilment.Design(B, B + "-revision")),
            ApplicationFulfilment.State.PAUSED, "old-process", "人工继续"));
        store(value);
    }

    private CardApplication saved() {
        synchronized (storageLock) { return copy(record, CardApplication.class); }
    }

    private void store(CardApplication value) {
        synchronized (storageLock) { record = copy(value, CardApplication.class); }
    }

    private CardApplication persist(CardApplication value) {
        synchronized (storageLock) {
            if (!value.getMetadata().getVersion().equals(record.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale application");
            }
            if (value.getFulfilment() != null && record.getFulfilment() == null && failStartOnce.compareAndSet(true, false)) {
                throw new OptimisticLockingFailureException("first confirmation failed before commit");
            }
            if (value.getItemResults().size() > record.getItemResults().size() && failResultOnce.compareAndSet(true, false)) {
                throw new OptimisticLockingFailureException("result save failed before commit");
            }
            var next = copy(value, CardApplication.class);
            next.getMetadata().setVersion(record.getMetadata().getVersion() + 1);
            record = copy(next, CardApplication.class);
            history.add(copy(next, CardApplication.class));
            if (next.getFulfilment() != null && next.getFulfilment().state() == ApplicationFulfilment.State.PAUSED) { paused.countDown(); }
            if (next.getState() == CardApplication.State.COMPLETED && next.getPendingAudit() == null) { completed.countDown(); }
            return copy(next, CardApplication.class);
        }
    }

    private Card physicalCard(int number) {
        var plan = saved().getAllocations().stream().filter(item -> item.number() == number).findFirst().orElseThrow();
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata(cardId(number)));
        card.getMetadata().setVersion(1L);
        var snapshots = plan.qsos().stream().map(hint -> {
            var qso = sourceQsos.get(hint.qsoId());
            return new Card.QsoSnapshot(hint.qsoId(), qso.getSpec().activityId(), qso.getSpec().fields(), null);
        }).toList();
        card.setSpec(new Card.Spec(SCOPE, plan.cardDesignId(), "申请卡款", snapshots, Card.Stage.CREATION,
            false, false, null, null, "alice", SUBMITTED.plusSeconds(100 + number), "alice", SUBMITTED.plusSeconds(100 + number)));
        card.setApplicationSource(new Card.ApplicationSource(ID, plan.commandId(ID), number));
        if (saved().getSpec().kind() == CardApplication.Kind.EYEBALL) {
            card.setEyeball(new Card.EyeballSnapshot(null,
                EyeballFields.fromApplication("BI1ABC/P", "BG1ABC/QRP", SUBMITTED, null), EyeballExchange.Kind.ONLINE, null));
        }
        return card;
    }

    private String cardId(int number) {
        var plan = saved().getAllocations().stream().filter(item -> item.number() == number).findFirst().orElseThrow();
        return RequestIdentity.name("application-card", SCOPE, plan.commandId(ID));
    }

    private static CardApplication application() {
        var value = new CardApplication();
        value.setMetadata(RequestIdentity.metadata(ID));
        value.getMetadata().setVersion(1L);
        value.setSpec(new CardApplication.Spec(SCOPE, CardApplication.Kind.EYEBALL, "BI1ABC/P", "BG1ABC/QRP", SUBMITTED,
            List.of(new CardApplication.Selection(null, null, null, A, "A", "v1"),
                new CardApplication.Selection(null, null, null, B, "B", "v1")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("收件人", null, "PRIVATE_ADDRESS", "中国", null, null), null, null),
            "private@example.test", null, "digest"));
        value.setAllocations(List.of(new ApplicationAllocation(1, A, List.of()), new ApplicationAllocation(2, B, List.of())));
        value.decide(new CardApplication.Decision(CardApplication.State.APPROVED, "reviewer", SUBMITTED.plusSeconds(30), null));
        return value;
    }

    private static CardDesign design(String id) {
        var value = new CardDesign();
        value.setMetadata(RequestIdentity.metadata(id));
        value.getMetadata().setVersion(5L);
        value.setBusinessRevision(id + "-revision");
        value.setSpec(new CardDesign.Spec(SCOPE, "申请卡款", new CardDesign.Usages(true, true, true), "v1", true, false,
            1L, 2L, "alice", SUBMITTED, "alice", SUBMITTED));
        return value;
    }

    private static User user(String name, Instant identity) {
        var value = new User();
        value.setMetadata(RequestIdentity.metadata(name));
        value.getMetadata().setCreationTimestamp(identity);
        value.setSpec(new User.UserSpec());
        return value;
    }

    private static ListOptions qsoCardQuery(String id) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE))
            .andQuery(equal("spec.currentQsoIds", id)).build();
    }

    private static ListOptions cardQuery(String design) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", SCOPE)).andQuery(equal("applicationId", ID));
        if (design != null) { options.andQuery(equal("spec.cardDesignId", design)); }
        return options.build();
    }

    private static Actor actor(String username) { return new Actor(username, false, true, true); }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(5, TimeUnit.SECONDS)).as("background state must be persisted").isTrue();
    }

    private static <T> T copy(T value, Class<T> type) {
        if (value == null) { return null; }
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

    private record Attempt(String actor, ReservedCard command) { }
}
