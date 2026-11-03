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
import com.bi1kbu.qsl.backup.BackupVersions;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class CardBuildServiceTest {
    private static final String INSTANCE = "callsign-a";
    private static final String BATCH = "batch-a";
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
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.just(currentStock().batch()));
        when(stock.getDesign(alice, INSTANCE, "design-a"))
            .thenReturn(Mono.just(currentStock().design()));
    }

    @AfterEach
    void stop() { service.stop(); }

    @Test
    void existingCardWithoutReceiptCanRecoverAfterCapacityShrinks() throws Exception {
        restoreStaleQso();
        String requestId = UUID.nameUUIDFromBytes((TASK_ID + ":card:1")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        String cardId = RequestIdentity.name("card", INSTANCE + ":alice", requestId);
        var existing = new Card();
        existing.setMetadata(RequestIdentity.metadata(cardId));
        existing.setSpec(new Card.Spec(INSTANCE, "design-a", BATCH, "design",
            List.of(new Card.QsoSnapshot("qso-a", null, null, null),
                new Card.QsoSnapshot("qso-b", null, null, null)), Card.Stage.CREATION,
            false, false, null, null, "alice", IDENTITY, "alice", IDENTITY));
        when(client.fetch(Card.class, cardId)).thenReturn(Mono.just(existing));
        var view = mock(CardModels.CardView.class);
        when(view.cardId()).thenReturn(cardId);
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "已删除库存不可读取")));
        var saved = new CountDownLatch(1);
        when(cards.create(eq(alice), eq(INSTANCE), any(CardModels.CreateCard.class)))
            .thenReturn(Mono.just(view));
        when(client.create(any(CardBuildItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildItem item = call.getArgument(0);
            receipts.put(item.getMetadata().getName(), item);
            saved.countDown();
            return item;
        }));

        var result = service.resume(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, null, null)).block();

        assertThat(result.stockIssue()).contains("已删除库存不可读取");
        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receipts.values()).singleElement().satisfies(item -> {
            assertThat(item.getState()).isEqualTo(CardBuildItem.State.CREATED);
            assertThat(item.getCardId()).isEqualTo(cardId);
        });
    }

    @Test
    void restoredStaleQsoSkipsTheWholeCardWithoutCallingTheCreationService() throws Exception {
        restoreStaleQso();
        var current = stock(2L, 2L);
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.just(current.batch()));
        when(stock.getDesign(alice, INSTANCE, "design-a")).thenReturn(Mono.just(current.design()));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        var saved = new CountDownLatch(1);
        when(client.create(any(CardBuildItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildItem item = call.getArgument(0);
            receipts.put(item.getMetadata().getName(), item);
            saved.countDown();
            return item;
        }));

        service.resume(alice, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, 2L, 2L)).block();

        assertThat(saved.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receipts.values()).singleElement().satisfies(item -> {
            assertThat(item.getState()).isEqualTo(CardBuildItem.State.SKIPPED);
            assertThat(item.getReason()).contains("恢复前通联已变化");
        });
        verify(cards, never()).create(any(), any(), any());
    }

    @Test
    void restoredStaleStockRequiresConfirmationEvenWhenRestoredVersionNumbersCoincide() {
        var sameNumbers = stock(1L, 2L);
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.just(sameNumbers.batch()));
        when(stock.getDesign(alice, INSTANCE, "design-a")).thenReturn(Mono.just(sameNumbers.design()));
        BackupVersions.rebase(task, Map.of(
            "Qso/qso-a", new BackupVersions.VersionPair(1L, 1L),
            "Qso/qso-b", new BackupVersions.VersionPair(1L, 1L),
            "CardDesign/design-a", new BackupVersions.VersionPair(2L, 1L),
            "CardBatch/" + BATCH, new BackupVersions.VersionPair(2L, 1L)));
        task.setState(CardBuildTask.State.DRAFT);

        var result = service.confirm(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, 1L, 1L)).block();

        assertThat(result.state()).isEqualTo(CardBuildTask.State.PAUSED);
        assertThat(result.reason()).contains("核对当前图片、容量和库存");
        assertThat(result.stockIssue()).contains("卡款或批次已变化");
        assertThat(BackupVersions.stockChanged(task)).isTrue();
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        assertThatThrownBy(() -> service.resume(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(task.getMetadata().getVersion(), null, null)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(cards, never()).create(any(), any(), any());
    }

    private void restoreStaleQso() {
        BackupVersions.rebase(task, Map.of(
            "Qso/qso-a", new BackupVersions.VersionPair(2L, 1L),
            "Qso/qso-b", new BackupVersions.VersionPair(1L, 1L),
            "CardDesign/design-a", new BackupVersions.VersionPair(1L, 1L),
            "CardBatch/" + BATCH, new BackupVersions.VersionPair(1L, 1L)));
    }

    @Test
    void changedQsoSkipsWholePlannedCardWithoutPartialReceipt() throws Exception {
        task.setSpec(new CardBuildTask.Spec(INSTANCE, BATCH, CardBuildTask.Scope.SELECTED,
            null, "digest",
            List.of(new CardBuildTask.PlanCard(1, List.of(hint("qso-a"), hint("qso-b")), null),
                new CardBuildTask.PlanCard(2, List.of(hint("qso-c")), null)),
            originalStock(), "alice", IDENTITY, IDENTITY));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        var saved = new CountDownLatch(2);
        var view = mock(CardModels.CardView.class);
        when(view.cardId()).thenReturn("card-c");
        when(cards.create(eq(alice), eq(INSTANCE), any(CardModels.CreateCard.class)))
            .thenAnswer(call -> ((CardModels.CreateCard) call.getArgument(2)).qsoIds().contains("qso-a")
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
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.just(unchanged.batch()));
        when(stock.getDesign(alice, INSTANCE, "design-a"))
            .thenReturn(Mono.just(unchanged.design()));

        service.resume(alice, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, 2L, 2L)).block();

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

    @Test
    void stockFailurePausesWithoutWritingSkippedReceipt() throws Exception {
        var unchanged = stock(2L, 2L);
        task.setAdoptedStock(snapshot(2L, 2L));
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.just(unchanged.batch()));
        when(stock.getDesign(alice, INSTANCE, "design-a"))
            .thenReturn(Mono.just(unchanged.design()));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());
        when(cards.create(eq(alice), eq(INSTANCE), any(CardModels.CreateCard.class)))
            .thenReturn(Mono.error(new CardCreationConflict(
                CardCreationConflict.Reason.STOCK_UNAVAILABLE, "库存不足")));
        var paused = new CountDownLatch(1);
        when(client.update(any(CardBuildTask.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardBuildTask value = call.getArgument(0);
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            task = value;
            if (value.getState() == CardBuildTask.State.PAUSED) { paused.countDown(); }
            return value;
        }));

        service.resume(alice, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, 2L, 2L)).block();

        assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(task.getReason()).contains("库存不足");
        assertThat(receipts).isEmpty();
    }

    @Test
    void unbuiltCardCannotContinueWithoutExplicitCurrentStockVersions() {
        var unchanged = stock(2L, 2L);
        task.setAdoptedStock(snapshot(2L, 2L));
        when(stock.getBatch(alice, INSTANCE, BATCH)).thenReturn(Mono.just(unchanged.batch()));
        when(stock.getDesign(alice, INSTANCE, "design-a"))
            .thenReturn(Mono.just(unchanged.design()));
        when(client.fetch(eq(Card.class), any(String.class))).thenReturn(Mono.empty());

        assertThatThrownBy(() -> service.resume(alice, INSTANCE, TASK_ID,
            new CardBuildModels.Continue(1L, null, null)).block())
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
        when(stock.getBatch(bob, INSTANCE, BATCH)).thenReturn(Mono.just(currentStock().batch()));
        when(stock.getDesign(bob, INSTANCE, "design-a"))
            .thenReturn(Mono.just(currentStock().design()));
        task.setState(CardBuildTask.State.DRAFT);
        service.confirm(bob, INSTANCE, TASK_ID, new CardBuildModels.Continue(1L, null, null)).block();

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
            new CardBuildModels.Continue(1L, 2L, 2L)).block())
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
            new CardBuildModels.Continue(1L, 2L, 2L)).block())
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
        value.setSpec(new CardBuildTask.Spec(INSTANCE, BATCH, CardBuildTask.Scope.SELECTED,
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
        return new CardBuildTask.QsoHint(id, 1L, "BI1ABC", "JA1XYZ", "2025-01-01",
            "09:00:00", "CW", "20m", "14.050");
    }

    private static CardBuildTask.StockSnapshot originalStock() {
        return snapshot(1L, 2L);
    }

    private static FullStock currentStock() {
        return stock(2L, 1L);
    }

    private static CardBuildTask.StockSnapshot snapshot(long version, long capacity) {
        return new CardBuildTask.StockSnapshot(new CardBuildTask.DesignSnapshot(
            "design-a", version, "design", CardDesign.Purpose.QSL, capacity, null),
            new CardBuildTask.BatchSnapshot(BATCH, version, "batch", 100, 0));
    }

    private static FullStock stock(long version, long capacity) {
        var design = new StockModels.DesignView("design-a", INSTANCE, version, "design",
            CardDesign.Purpose.QSL, "v1", true, false, capacity,
            "alice", IDENTITY, "alice", IDENTITY, false, null);
        var batch = new StockModels.BatchView(BATCH, INSTANCE, version, "design-a", "batch",
            100, 100, 0, 100, false, true, false,
            "alice", IDENTITY, "alice", IDENTITY, false);
        return new FullStock(design, batch);
    }

    private record FullStock(StockModels.DesignView design, StockModels.BatchView batch) { }
}
