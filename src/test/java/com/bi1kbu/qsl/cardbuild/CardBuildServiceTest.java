package com.bi1kbu.qsl.cardbuild;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardCreationConflict;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class CardBuildServiceTest {
    private static final String INSTANCE = "callsign-a";
    private static final String DESIGN = "design-a";
    private static final String TASK_ID = "build-a";
    private static final Instant IDENTITY = Instant.parse("2025-01-01T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final AccessControl access = mock(AccessControl.class);
    private final QsoSelection selection = mock(QsoSelection.class);
    private final StockService stock = mock(StockService.class);
    private final CardService cards = mock(CardService.class);
    private final CardImageService images = mock(CardImageService.class);
    private final CardBuildOperations operations = new CardBuildOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final Actor alice = new Actor("alice", false, true, true);
    private final Map<String, CardBuildItem> receipts = new java.util.concurrent.ConcurrentHashMap<>();
    private CardBuildTask task;
    private CardBuildService service;

    @BeforeEach
    void setUp() {
        service = new CardBuildService(client, callsigns, operations, audit, access,
            selection, stock, cards, images);
        service.start();
        task = task(List.of(hint("qso-a"), hint("qso-b")));
        var instance = mock(CallsignInstance.class);
        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P03)).thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(alice, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.just(instance));
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        var user = new User();
        user.setMetadata(RequestIdentity.metadata("alice"));
        user.getMetadata().setCreationTimestamp(IDENTITY);
        user.setSpec(new User.UserSpec());
        when(client.fetch(User.class, "alice")).thenReturn(Mono.just(user));
        when(client.fetch(eq(CardBuildTask.class), eq(TASK_ID))).thenAnswer(call -> Mono.just(task));
        when(client.get(eq(CardBuildTask.class), eq(TASK_ID))).thenAnswer(call -> Mono.just(task));
        when(client.fetch(eq(CardBuildItem.class), any(String.class))).thenAnswer(call ->
            Mono.justOrEmpty(receipts.get(call.getArgument(1))));
        when(client.create(any(CardBuildItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildItem item = call.getArgument(0);
            receipts.put(item.getMetadata().getName(), item);
            return item;
        }));
        when(client.update(any(CardBuildTask.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildTask value = call.getArgument(0);
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            task = value;
            return value;
        }));
        when(client.countBy(eq(CardBuildItem.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty());
        when(images.view(any())).thenReturn(Mono.empty());
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.just(currentStock()));
    }

    @AfterEach
    void stop() { service.stop(); }

    @Test
    void emptyKeywordSelectionDoesNotCreateAnUnfilteredTask() {
        String requestId = UUID.randomUUID().toString();
        String id = RequestIdentity.name("card-build", INSTANCE + ":alice", requestId);
        when(client.fetch(CardBuildTask.class, id)).thenReturn(Mono.empty());
        var query = QsoQuery.of(null, null, null, "20m", null, null, "no match", 1, 100);
        var empty = new ResponseStatusException(HttpStatus.BAD_REQUEST, "筛选范围为空");
        when(selection.selectForCardBuild(alice, INSTANCE, null, query)).thenReturn(Mono.error(empty));
        var request = new CardBuildModels.Create(requestId, DESIGN, CardBuildTask.Scope.FILTERED,
            List.of(), new CardBuildTask.Filters(null, null, null, "20m", null, null, "no match"));

        assertThatThrownBy(() -> service.create(alice, INSTANCE, request).block()).isSameAs(empty);
        verify(client, never()).create(any(CardBuildTask.class));
    }

    @Test
    void previewExcludesSuppressedQsoWithoutDroppingOtherSelectedQsosOrConsumingStock() {
        String requestId = UUID.randomUUID().toString();
        String id = RequestIdentity.name("card-build", INSTANCE + ":alice", requestId);
        var selected = List.of("qso-ready", "qso-suppressed");
        var ready = qso("qso-ready", false);
        var suppressed = qso("qso-suppressed", true);
        when(client.fetch(CardBuildTask.class, id)).thenReturn(Mono.empty());
        when(selection.selectForCardBuild(eq(alice), eq(INSTANCE), eq(selected), any(QsoQuery.class)))
            .thenReturn(Mono.just(List.of(ready, suppressed)));
        when(client.countBy(eq(Card.class), any(ListOptions.class))).thenReturn(Mono.just(0L));
        when(client.create(any(CardBuildTask.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            task = call.getArgument(0);
            task.getMetadata().setVersion(1L);
            return task;
        }));
        var request = new CardBuildModels.Create(requestId, DESIGN, CardBuildTask.Scope.SELECTED,
            selected, null);

        var result = service.create(alice, INSTANCE, request).block();

        assertThat(result.state()).isEqualTo(CardBuildTask.State.DRAFT);
        assertThat(result.counts()).containsEntry("READY", 1L).containsEntry("SKIPPED", 1L);
        assertThat(task.getSpec().plan()).hasSize(2);
        assertThat(task.getSpec().plan()).anySatisfy(item -> {
            assertThat(item.qsos()).extracting(CardBuildTask.QsoHint::qsoId).containsExactly("qso-ready");
            assertThat(item.exclusionReason()).isNull();
        }).anySatisfy(item -> {
            assertThat(item.qsos()).extracting(CardBuildTask.QsoHint::qsoId).containsExactly("qso-suppressed");
            assertThat(item.exclusionReason()).contains("暂不发纸质卡");
        });
        assertThat(receipts).isEmpty();
        assertThat(suppressed.getCardSuppressed()).isTrue();
        verify(cards, never()).createPlanned(any(), any(), any());
        verify(client, never()).create(any(Card.class));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void filteredPreviewRetryRecognizesStoredDigestAndRejectsChangedKeyword() {
        String requestId = UUID.randomUUID().toString();
        String id = RequestIdentity.name("card-build", INSTANCE + ":alice", requestId);
        var previous = new CardBuildTask.Filters(null, null, "", "20m", "", "", null);
        String originalDigest = RequestIdentity.digest(DESIGN, "FILTERED", "[]",
            "Filters[from=null, to=null, activityId=, band=20m, mode=, call=]");
        var saved = task.getSpec();
        task.getMetadata().setName(id);
        task.setSpec(new CardBuildTask.Spec(INSTANCE, DESIGN, CardBuildTask.Scope.FILTERED,
            previous, originalDigest, saved.plan(), saved.stock(), "alice", IDENTITY, IDENTITY));
        when(client.fetch(CardBuildTask.class, id)).thenReturn(Mono.just(task));

        var retry = new CardBuildModels.Create(requestId, DESIGN, CardBuildTask.Scope.FILTERED,
            List.of(), previous);
        assertThat(service.create(alice, INSTANCE, retry).block().id()).isEqualTo(id);

        var changed = new CardBuildModels.Create(requestId, DESIGN, CardBuildTask.Scope.FILTERED,
            List.of(), new CardBuildTask.Filters(null, null, "", "20m", "", "", "FT8"));
        assertThatThrownBy(() -> service.create(alice, INSTANCE, changed).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void existingCardWithoutReceiptCanRecoverAfterCapacityShrinks() throws Exception {
        String requestId = UUID.nameUUIDFromBytes((TASK_ID + ":card:1")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        String cardId = RequestIdentity.name("card", INSTANCE + ":alice", requestId);
        var existing = new Card();
        existing.setMetadata(RequestIdentity.metadata(cardId));
        existing.setSpec(new Card.Spec(INSTANCE, "design-a", "design",
            List.of(new Card.QsoSnapshot("qso-a", null, null, null),
                new Card.QsoSnapshot("qso-b", null, null, null)), Card.Stage.CREATION,
            false, false, null, null, "alice", IDENTITY, "alice", IDENTITY));
        when(client.fetch(Card.class, cardId)).thenReturn(Mono.just(existing));
        var view = mock(CardModels.CardView.class);
        when(view.cardId()).thenReturn(cardId);
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "已删除库存不可读取")));
        var saved = new CountDownLatch(1);
        when(cards.createPlanned(eq(alice), eq(INSTANCE), any(CardModels.PlannedCard.class)))
            .thenReturn(Mono.just(view));
        when(client.create(any(CardBuildItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildItem item = call.getArgument(0);
            receipts.put(item.getMetadata().getName(), item);
            saved.countDown();
            return item;
        }));

        var result = service.resume(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, null)).block();

        assertThat(result.stockIssue()).contains("已删除库存不可读取");
        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receipts.values()).singleElement().satisfies(item -> {
            assertThat(item.getState()).isEqualTo(CardBuildItem.State.CREATED);
            assertThat(item.getCardId()).isEqualTo(cardId);
        });
    }

    @Test
    void restoredStaleStockRequiresConfirmationEvenWhenHaloVersionsCoincide() {
        var current = stock(1L, 2L);
        var changed = new StockService.CardBuildStock(current.design(), current.inventory(), "design-changed");
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.just(changed));
        task.setState(CardBuildTask.State.DRAFT);

        var result = service.confirm(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, 1L)).block();

        assertThat(result.state()).isEqualTo(CardBuildTask.State.PAUSED);
        assertThat(result.stockIssue()).contains("卡款已变化");
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.resume(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(task.getMetadata().getVersion(), null)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(cards, never()).createPlanned(any(), any(), any());
    }

    @Test
    void restoredHaloVersionsZeroKeepUnchangedFrozenBusinessRevisions() throws Exception {
        var zero = stock(0L, 2L);
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.just(
            new StockService.CardBuildStock(zero.design(), zero.inventory(), "design-1")));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        var view = mock(CardModels.CardView.class);
        when(view.cardId()).thenReturn("card-restored");
        when(cards.createPlanned(eq(alice), eq(INSTANCE), any(CardModels.PlannedCard.class)))
            .thenAnswer(call -> {
                CardModels.PlannedCard command = call.getArgument(2);
                assertThat(command.qsoBusinessRevisions()).containsEntry("qso-a", "qso-a-revision")
                    .containsEntry("qso-b", "qso-b-revision");
                assertThat(command.designBusinessRevision()).isEqualTo("design-1");
                return Mono.just(view);
            });
        var saved = new CountDownLatch(1);
        when(client.create(any(CardBuildItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildItem item = call.getArgument(0);
            receipts.put(item.getMetadata().getName(), item);
            saved.countDown();
            return item;
        }));

        assertThat(service.get(alice, INSTANCE, TASK_ID).block().stockIssue()).isNull();
        service.resume(alice, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, 0L)).block();

        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receipts.values()).singleElement().satisfies(item ->
            assertThat(item.getState()).isEqualTo(CardBuildItem.State.CREATED));
    }

    @Test
    void changedQsoSkipsWholePlannedCardWithoutPartialReceipt() throws Exception {
        task.setSpec(new CardBuildTask.Spec(INSTANCE, DESIGN, CardBuildTask.Scope.SELECTED,
            null, "digest",
            List.of(new CardBuildTask.PlanCard(1, List.of(hint("qso-a"), hint("qso-b")), null),
                new CardBuildTask.PlanCard(2, List.of(hint("qso-c")), null)),
            originalStock(), "alice", IDENTITY, IDENTITY));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        var saved = new CountDownLatch(2);
        var view = mock(CardModels.CardView.class);
        when(view.cardId()).thenReturn("card-c");
        when(cards.createPlanned(eq(alice), eq(INSTANCE), any(CardModels.PlannedCard.class)))
            .thenAnswer(call -> ((CardModels.PlannedCard) call.getArgument(2)).qsoIds().contains("qso-a")
                ? Mono.error(new CardCreationConflict(CardCreationConflict.Reason.QSO_CHANGED, "通联已变化"))
                : Mono.just(view));
        when(client.create(any(CardBuildItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildItem item = call.getArgument(0);
            receipts.put(item.getMetadata().getName(), item);
            saved.countDown();
            return item;
        }));
        var unchanged = stock(2L, 2L);
        task.setAdoptedStock(snapshot(2L, 2L));
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.just(unchanged));

        service.resume(alice, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, 2L)).block();

        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receipts.values()).hasSize(2);
        assertThat(receipts.values()).anySatisfy(item -> {
            assertThat(item.getSpec().number()).isEqualTo(1);
            assertThat(item.getState()).isEqualTo(CardBuildItem.State.SKIPPED);
            assertThat(item.getCardId()).isNull();
            assertThat(item.getReason()).contains("通联已变化");
        }).anySatisfy(item -> {
            assertThat(item.getSpec().number()).isEqualTo(2);
            assertThat(item.getState()).isEqualTo(CardBuildItem.State.CREATED);
            assertThat(item.getCardId()).isEqualTo("card-c");
        });
    }

    @ParameterizedTest
    @EnumSource(value = CardCreationConflict.Reason.class, names = {"STOCK_UNAVAILABLE", "STOCK_CHANGED"})
    void stockFailurePausesWithoutWritingSkippedReceipt(CardCreationConflict.Reason reason) throws Exception {
        var unchanged = stock(2L, 2L);
        task.setAdoptedStock(snapshot(2L, 2L));
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.just(unchanged));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        when(cards.createPlanned(eq(alice), eq(INSTANCE), any(CardModels.PlannedCard.class)))
            .thenReturn(Mono.error(new CardCreationConflict(
                reason, "库存不可用或业务修订已变化")));
        var paused = new CountDownLatch(1);
        when(client.update(any(CardBuildTask.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildTask value = call.getArgument(0);
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            task = value;
            if (value.getState() == CardBuildTask.State.PAUSED) { paused.countDown(); }
            return value;
        }));

        service.resume(alice, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, 2L)).block();

        assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(task.getReason()).contains("库存不可用或业务修订已变化");
        assertThat(receipts).isEmpty();
    }

    @Test
    void unbuiltCardCannotContinueWithoutExplicitCurrentStockVersions() {
        var unchanged = stock(2L, 2L);
        task.setAdoptedStock(snapshot(2L, 2L));
        when(stock.forCardBuild(alice, INSTANCE, DESIGN)).thenReturn(Mono.just(unchanged));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());

        assertThatThrownBy(() -> service.resume(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, null)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(task.getState()).isEqualTo(CardBuildTask.State.PAUSED);
        assertThat(receipts).isEmpty();
    }

    @Test
    void differentAuthorizedConfirmerKeepsOriginalRunnerIdentity() {
        var bob = new Actor("bob", false, true, true);
        var instance = mock(CallsignInstance.class);
        when(callsigns.requireOperation(bob, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(bob, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.just(instance));
        when(stock.forCardBuild(bob, INSTANCE, DESIGN)).thenReturn(Mono.just(currentStock()));
        task.setState(CardBuildTask.State.DRAFT);
        service.confirm(bob, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, null)).block();

        assertThat(task.getRunner()).isEqualTo("alice");
        assertThat(task.getRunnerIdentity()).isEqualTo(IDENTITY);
        assertThat(task.getState()).isEqualTo(CardBuildTask.State.PAUSED);
    }

    @Test
    void originalRunnerRoleLossAndSameNameReplacementPreventResumption() {
        var bob = new Actor("bob", false, true, true);
        var instance = mock(CallsignInstance.class);
        when(callsigns.requireOperation(bob, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.just(instance));
        when(callsigns.requireAuditRecovery(bob, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.just(instance));
        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "原账号已失权")));
        assertThatThrownBy(() -> service.resume(bob, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, 2L)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.just(instance));
        var replacement = new User();
        replacement.setMetadata(RequestIdentity.metadata("alice"));
        replacement.getMetadata().setCreationTimestamp(IDENTITY.plusSeconds(1));
        replacement.setSpec(new User.UserSpec());
        when(client.fetch(User.class, "alice")).thenReturn(Mono.just(replacement));
        assertThatThrownBy(() -> service.resume(bob, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, 2L)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(receipts).isEmpty();
    }

    @Test
    void persistedRunningTaskIsReadAsPausedAfterRestart() {
        task.setState(CardBuildTask.State.RUNNING);
        task.setSession("older-process");

        var view = service.get(alice, INSTANCE, TASK_ID).block();

        assertThat(view.state()).isEqualTo(CardBuildTask.State.PAUSED);
        assertThat(view.reason()).contains("进程中断");
        assertThat(task.getState()).isEqualTo(CardBuildTask.State.RUNNING);
    }

    @Test
    void ordinaryTaskListingDoesNotDependOnAuditStorageOrChangeTask() {
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计暂不可用")));
        when(client.listBy(eq(CardBuildTask.class), any(ListOptions.class),
            any(run.halo.app.extension.PageRequest.class)))
            .thenReturn(Mono.just(new run.halo.app.extension.ListResult<>(1, 20, 1, List.of(task))));
        String before = run.halo.app.infra.utils.JsonUtils.objectToJson(task);

        var result = service.list(alice, INSTANCE, 1, 20).block();

        assertThat(result.total()).isEqualTo(1);
        assertThat(result.items()).extracting(CardBuildModels.Task::id).containsExactly(TASK_ID);
        assertThat(result.items().getFirst().counts()).containsEntry("READY", 1L)
            .containsEntry("CREATED", 0L).containsEntry("SKIPPED", 0L);
        assertThat(run.halo.app.infra.utils.JsonUtils.objectToJson(task)).isEqualTo(before);
        verify(audit, never()).append(any(AuditEvent.class));
        assertThat(receipts).isEmpty();
    }

    @Test
    void ordinaryTaskListingStillRejectsUnauthorizedUsersBeforeReadingTasks() {
        var denied = new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看任务");
        when(callsigns.requireAuditRecovery(alice, INSTANCE, PermissionNode.P03))
            .thenReturn(Mono.error(denied));
        var read = new java.util.concurrent.atomic.AtomicBoolean();
        when(client.listBy(eq(CardBuildTask.class), any(ListOptions.class),
            any(run.halo.app.extension.PageRequest.class))).thenReturn(Mono.defer(() -> {
                read.set(true);
                return Mono.just(new run.halo.app.extension.ListResult<>(1, 20, 1, List.of(task)));
            }));

        assertThatThrownBy(() -> service.list(alice, INSTANCE, 1, 20).block()).isSameAs(denied);

        assertThat(read.get()).isFalse();
        verify(audit, never()).append(any(AuditEvent.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "items"})
    void failedReadAuditNeverReturnsTaskContent(String entry) {
        var unavailable = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计暂不可用");
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(unavailable));
        var original = task.getSpec();

        assertThatThrownBy(() -> { switch (entry) {
            case "task" -> service.get(alice, INSTANCE, TASK_ID).block();
            case "items" -> service.items(alice, INSTANCE, TASK_ID, 1, 20).block();
            default -> throw new AssertionError(entry);
        } }).isSameAs(unavailable);

        assertThat(task.getSpec()).isEqualTo(original);
        assertThat(task.getMetadata().getVersion()).isEqualTo(1L);
        assertThat(receipts).isEmpty();
    }

    private static CardBuildTask task(List<CardBuildTask.QsoHint> qsos) {
        var value = new CardBuildTask();
        value.setMetadata(RequestIdentity.metadata(TASK_ID));
        value.getMetadata().setVersion(1L);
        value.setSpec(new CardBuildTask.Spec(INSTANCE, DESIGN, CardBuildTask.Scope.SELECTED,
            null, "digest",
            List.of(new CardBuildTask.PlanCard(1, qsos, null)), originalStock(),
            "alice", IDENTITY, IDENTITY));
        value.setState(CardBuildTask.State.PAUSED);
        value.setRunner("alice");
        value.setRunnerIdentity(IDENTITY);
        value.setAdoptedStock(originalStock());
        return value;
    }

    private static CardBuildTask.QsoHint hint(String id) {
        return new CardBuildTask.QsoHint(id, id + "-revision", "BI1ABC", "JA1XYZ", "2025-01-01",
            "09:00:00", "CW", "20m", "14.050");
    }

    private static Qso qso(String id, boolean suppressed) {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setBusinessRevision(id + "-revision");
        value.setCardSuppressed(suppressed);
        value.setSpec(new Qso.Spec(INSTANCE, null,
            new QsoFields(null, "09:00:00", "BI1ABC", "JA1XYZ", "CW", "20m",
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null),
            "alice", IDENTITY, "alice", IDENTITY));
        return value;
    }

    private static CardBuildTask.StockSnapshot originalStock() {
        return snapshot(1L, 2L);
    }

    private static StockService.CardBuildStock currentStock() {
        return stock(2L, 1L);
    }

    private static CardBuildTask.StockSnapshot snapshot(long version, long capacity) {
        return new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design-a", "design-" + version, "design", new CardDesign.Usages(true, false, false), capacity, null),
            new StockModels.DesignInventory(DESIGN, 100, 0, 0, 0, 0, 0, 100, 100, false));
    }

    private static StockService.CardBuildStock stock(long version, long capacity) {
        var design = new StockModels.DesignView("design-a", INSTANCE, version, "design",
            new CardDesign.Usages(true, false, false), "v1", true, false, capacity,
            "alice", IDENTITY, "alice", IDENTITY, false, null, 100L, null, null,
            CardDesign.Side.FRONT, CardDesign.Side.BACK, null, "layout");
        var inventory = new StockModels.DesignInventory(DESIGN, 100, 0, 0, 0, 0, 0, 100, 100, false);
        return new StockService.CardBuildStock(design, inventory, "design-" + version);
    }

}
