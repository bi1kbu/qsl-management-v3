package com.bi1kbu.qsl.bulkfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class FillServiceTest {
    private static final String INSTANCE = "callsign-a";
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final AccessControl access = mock(AccessControl.class);
    private final QsoImportMutations mutations = mock(QsoImportMutations.class);
    private final FillOperations operations = new FillOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor bob = new Actor("bob", false, true, true);
    private final Map<String, Qso> qsos = new HashMap<>();
    private final Map<String, FillTask> tasks = new HashMap<>();
    private final Map<String, FillItem> items = new HashMap<>();
    private FillService service;

    @BeforeEach
    void setUp() {
        service = new FillService(client, callsigns, operations, audit, access, mutations);
        service.start();
        when(callsigns.requireOperation(eq(alice), eq(INSTANCE), eq(PermissionNode.P02)))
            .thenReturn(Mono.just(mock(CallsignInstance.class)));
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty());
        when(client.fetch(eq(Qso.class), any(String.class))).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(qsos.get(call.getArgument(1)))));
        when(client.fetch(eq(FillTask.class), any(String.class))).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(tasks.get(call.getArgument(1)))));
        when(client.get(eq(FillTask.class), any(String.class))).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(tasks.get(call.getArgument(1)))));
        when(client.fetch(eq(FillItem.class), any(String.class))).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(items.get(call.getArgument(1)))));
        when(client.get(eq(FillItem.class), any(String.class))).thenAnswer(call ->
            Mono.defer(() -> Mono.justOrEmpty(items.get(call.getArgument(1)))));
        when(client.create(any(FillTask.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            FillTask task = call.getArgument(0);
            task.getMetadata().setVersion(1L);
            tasks.put(task.getMetadata().getName(), task);
            return task;
        }));
        when(client.update(any(FillTask.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            FillTask task = call.getArgument(0);
            task.getMetadata().setVersion(task.getMetadata().getVersion() + 1);
            tasks.put(task.getMetadata().getName(), task);
            return task;
        }));
        when(client.create(any(FillItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            FillItem item = call.getArgument(0); items.put(item.getMetadata().getName(), item); return item;
        }));
        when(client.listBy(eq(FillItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> Mono.just(new ListResult<>(1, 1, 0, List.of())));
    }

    @AfterEach
    void stop() { service.stop(); }

    @Test
    void previewFreezesDeduplicatedInstanceTargetsAndDoesNotWriteQso() {
        qsos.put("qso-1", qso("qso-1", INSTANCE, false, null));
        qsos.put("qso-2", qso("qso-2", INSTANCE, true, null));
        var input = create(List.of("qso-1", "qso-1", "qso-2"));

        var result = service.create(alice, INSTANCE, input).block();
        var replay = service.create(alice, INSTANCE, input).block();

        assertThat(result.state()).isEqualTo(FillTask.State.DRAFT);
        assertThat(result.total()).isEqualTo(1);
        assertThat(tasks.get(result.id()).getSpec().targetIds()).containsExactly("qso-1");
        assertThat(items.values()).singleElement().satisfies(item -> {
            assertThat(item.getState()).isEqualTo(FillItem.State.READY);
            assertThat(item.getSpec().preview()).singleElement()
                .satisfies(diff -> assertThat(diff.field()).isEqualTo("myCity"));
        });
        assertThat(replay.id()).isEqualTo(result.id());
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void selectedForeignQsoIsRejectedBeforeTaskCreation() {
        qsos.put("foreign", qso("foreign", "callsign-b", false, null));

        assertThatThrownBy(() -> service.create(alice, INSTANCE, create(List.of("foreign"))).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(tasks).isEmpty();
    }

    @Test
    void deletedQsoMasksFrozenPreviewForOrdinaryReaderButShowsItToManager() {
        var instance = mock(CallsignInstance.class);
        Actor manager = new Actor("manager", false, true, true);
        when(callsigns.requireAccessible(any(Actor.class), eq(INSTANCE))).thenReturn(Mono.just(instance));
        when(callsigns.permissions(alice, instance)).thenReturn(Mono.just(permissions(false)));
        when(callsigns.permissions(manager, instance)).thenReturn(Mono.just(permissions(true)));

        var task = new FillTask();
        task.setMetadata(RequestIdentity.metadata("fill-deleted"));
        task.setSpec(new FillTask.Spec(INSTANCE, "digest",
            new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, List.of("deleted-qso")),
            FillPatch.parse(Map.of("myCity", "北京")), "核实记录", false, List.of("deleted-qso"),
            "alice", Instant.EPOCH));
        tasks.put("fill-deleted", task);
        qsos.put("deleted-qso", qso("deleted-qso", INSTANCE, true, "原城市"));
        var item = new FillItem();
        item.setMetadata(RequestIdentity.metadata("fill-item-deleted"));
        item.setSpec(new FillItem.Spec("fill-deleted", INSTANCE, 1, "deleted-qso",
            List.of(new QsoFieldMerge.Diff("myCity", "原城市", "北京", QsoFieldMerge.DiffKind.FILL)),
            null));
        item.setState(FillItem.State.READY);
        items.put("fill-item-deleted", item);
        when(client.listBy(eq(FillItem.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 20, 1, List.of(item))));

        var ordinary = service.items(alice, INSTANCE, "fill-deleted", 1, 20).block();
        var elevated = service.items(manager, INSTANCE, "fill-deleted", 1, 20).block();

        assertThat(ordinary.items()).singleElement().satisfies(view -> {
            assertThat(view.preview()).isEmpty();
            assertThat(view.previewError()).isEqualTo("记录已删除或无权查看其字段");
        });
        assertThat(elevated.items()).singleElement().satisfies(view -> {
            assertThat(view.preview()).containsExactlyElementsOf(item.getSpec().preview());
            assertThat(view.previewError()).isNull();
        });
    }

    private static ApiModels.InstancePermissions permissions(boolean p02Manage) {
        return new ApiModels.InstancePermissions(true, true, true, p02Manage, true, true,
            true, true, true, true, true, true, true);
    }

    @Test
    void executionStoresTheOriginalActorAndMutationReceipt() {
        String taskId = "fill-a";
        String itemId = "fill-item-a";
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        qsos.put("qso-1", qso("qso-1", INSTANCE, false, null));
        var task = new FillTask();
        task.setMetadata(RequestIdentity.metadata(taskId));
        task.setSpec(new FillTask.Spec(INSTANCE, "digest",
            new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, List.of("qso-1")),
            FillPatch.parse(Map.of("myCity", "北京")), "纸质日志", false,
            List.of("qso-1"), "alice", identity));
        task.setState(FillTask.State.RUNNING);
        task.setRunner("alice");
        task.setRunnerIdentity(identity);
        var item = new FillItem();
        item.setMetadata(RequestIdentity.metadata(itemId));
        item.setSpec(new FillItem.Spec(taskId, INSTANCE, 1, "qso-1", List.of(), null));
        item.setState(FillItem.State.READY);
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(client.fetch(eq(User.class), eq("alice"))).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata("alice"));
            user.getMetadata().setCreationTimestamp(identity);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.update(any(FillItem.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(mutations.recover(eq(alice), eq(INSTANCE), eq("qso-1"), eq(itemId)))
            .thenReturn(Mono.empty());
        when(mutations.fillEmpty(eq(alice), eq(INSTANCE), eq("qso-1"), eq(itemId),
            any(QsoFields.class), eq("纸质日志"), any(Instant.class), eq(false)))
            .thenReturn(Mono.just(new QsoImportMutations.FillResult("qso-1", List.of("myCity"), false)));

        var result = service.processItem(task, alice, item).block();

        assertThat(result.getState()).isEqualTo(FillItem.State.APPLIED);
        assertThat(result.getChangedFields()).containsExactly("myCity");
        assertThat(result.getActor()).isEqualTo("alice");
        assertThat(result.getActorIdentity()).isEqualTo(identity);
        assertThat(result.getAttemptedAt()).isNotNull();
        verify(callsigns, times(2)).requireOperation(alice, INSTANCE, PermissionNode.P02);
    }

    @Test
    void currentRunnerCanRecoverWrittenReceiptWithoutReusingRevokedOriginalActor() {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        Actor bob = new Actor("bob", false, true, true);
        var task = new FillTask();
        task.setMetadata(RequestIdentity.metadata("fill-b"));
        task.setSpec(new FillTask.Spec(INSTANCE, "digest",
            new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, List.of("qso-1")),
            FillPatch.parse(Map.of("myCity", "北京")), "纸质日志", false,
            List.of("qso-1"), "alice", identity));
        task.setState(FillTask.State.RUNNING);
        task.setRunner("bob");
        task.setRunnerIdentity(identity);
        var item = new FillItem();
        item.setMetadata(RequestIdentity.metadata("fill-item-b"));
        item.setSpec(new FillItem.Spec("fill-b", INSTANCE, 1, "qso-1", List.of(), null));
        item.setState(FillItem.State.READY);
        item.setActor("alice");
        item.setActorIdentity(identity);
        item.setAttemptedAt(Instant.parse("2026-10-23T12:00:00Z"));
        when(callsigns.requireOperation(eq(bob), eq(INSTANCE), eq(PermissionNode.P02)))
            .thenReturn(Mono.just(mock(CallsignInstance.class)));
        when(client.fetch(eq(User.class), eq("bob"))).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata("bob"));
            user.getMetadata().setCreationTimestamp(identity);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.update(any(FillItem.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(mutations.recover(eq(bob), eq(INSTANCE), eq("qso-1"), eq("fill-item-b")))
            .thenReturn(Mono.just(new QsoImportMutations.FillResult("qso-1", List.of("myCity"), true)));

        var result = service.processItem(task, bob, item).block();

        assertThat(result.getState()).isEqualTo(FillItem.State.APPLIED);
        assertThat(result.getActor()).isEqualTo("alice");
        assertThat(result.getAttemptedAt()).isEqualTo(Instant.parse("2026-10-23T12:00:00Z"));
        verifyNoInteractions(access);
        verify(mutations, never()).fillEmpty(any(), any(), any(), any(), any(), any(), any(), eq(false));
    }

    @Test
    void executionSkipsTargetDeletedAfterPreview() {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        qsos.put("qso-1", qso("qso-1", INSTANCE, true, null));
        var task = new FillTask();
        task.setMetadata(RequestIdentity.metadata("fill-deleted"));
        task.setSpec(new FillTask.Spec(INSTANCE, "digest",
            new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, List.of("qso-1")),
            FillPatch.parse(Map.of("myCity", "北京")), "纸质日志", false,
            List.of("qso-1"), "alice", identity));
        task.setState(FillTask.State.RUNNING);
        task.setRunner("alice");
        task.setRunnerIdentity(identity);
        var item = new FillItem();
        item.setMetadata(RequestIdentity.metadata("fill-item-deleted"));
        item.setSpec(new FillItem.Spec("fill-deleted", INSTANCE, 1, "qso-1", List.of(), null));
        item.setState(FillItem.State.READY);
        when(client.fetch(eq(User.class), eq("alice"))).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata("alice"));
            user.getMetadata().setCreationTimestamp(identity);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.update(any(FillItem.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(mutations.recover(eq(alice), eq(INSTANCE), eq("qso-1"), eq("fill-item-deleted")))
            .thenReturn(Mono.empty());

        var result = service.processItem(task, alice, item).block();

        assertThat(result.getState()).isEqualTo(FillItem.State.SKIPPED);
        assertThat(result.getError()).contains("已删除");
        verify(mutations, never()).fillEmpty(any(), any(), any(), any(), any(), any(), any(), eq(false));
    }

    @Test
    void confirmingRunsPersistedItemsInBackground() throws InterruptedException {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        qsos.put("qso-1", qso("qso-1", INSTANCE, false, null));
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(client.fetch(eq(User.class), eq("alice"))).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata("alice"));
            user.getMetadata().setCreationTimestamp(identity);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.update(any(FillItem.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(mutations.recover(eq(alice), eq(INSTANCE), eq("qso-1"), any(String.class)))
            .thenReturn(Mono.empty());
        var applied = new CountDownLatch(1);
        when(mutations.fillEmpty(eq(alice), eq(INSTANCE), eq("qso-1"), any(String.class),
            any(QsoFields.class), any(String.class), any(Instant.class), eq(false)))
            .thenAnswer(call -> Mono.fromSupplier(() -> {
                applied.countDown();
                return new QsoImportMutations.FillResult("qso-1", List.of("myCity"), false);
            }));
        var draft = service.create(alice, INSTANCE, create(List.of("qso-1"))).block();

        service.confirm(alice, INSTANCE, draft.id(), draft.version()).block();

        assertThat(applied.await(5, TimeUnit.SECONDS)).isTrue();
        for (int attempt = 0; attempt < 100 && tasks.get(draft.id()).getState() != FillTask.State.COMPLETED;
             attempt++) { Thread.sleep(20); }
        assertThat(tasks.get(draft.id()).getState()).isEqualTo(FillTask.State.COMPLETED);
        assertThat(items.values()).singleElement()
            .satisfies(item -> assertThat(item.getState()).isEqualTo(FillItem.State.APPLIED));
    }

    @Test
    void manualResumeAfterInterruptionSkipsAlreadyAppliedItem() throws InterruptedException {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        qsos.put("qso-1", qso("qso-1", INSTANCE, false, null));
        qsos.put("qso-2", qso("qso-2", INSTANCE, false, null));
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(client.fetch(eq(User.class), eq("alice"))).thenAnswer(call -> {
            var user = new User();
            user.setMetadata(RequestIdentity.metadata("alice"));
            user.getMetadata().setCreationTimestamp(identity);
            user.setSpec(new User.UserSpec());
            return Mono.just(user);
        });
        when(client.update(any(FillItem.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(mutations.recover(eq(alice), eq(INSTANCE), eq("qso-2"), any(String.class)))
            .thenReturn(Mono.empty());
        var applied = new CountDownLatch(1);
        when(mutations.fillEmpty(eq(alice), eq(INSTANCE), eq("qso-2"), any(String.class),
            any(QsoFields.class), any(String.class), any(Instant.class), eq(false)))
            .thenAnswer(call -> Mono.fromSupplier(() -> {
                applied.countDown();
                return new QsoImportMutations.FillResult("qso-2", List.of("myCity"), false);
            }));
        var draft = service.create(alice, INSTANCE, create(List.of("qso-1", "qso-2"))).block();
        FillTask task = tasks.get(draft.id());
        task.setState(FillTask.State.RUNNING);
        task.setSession("previous-halo-process");
        task.setRunner("alice");
        task.setRunnerIdentity(identity);
        FillItem first = items.values().stream().filter(item -> item.getSpec().qsoId().equals("qso-1"))
            .findFirst().orElseThrow();
        first.setState(FillItem.State.APPLIED);
        first.setChangedFields(List.of("myCity"));

        service.resume(alice, INSTANCE, draft.id(), task.getMetadata().getVersion()).block();

        assertThat(applied.await(5, TimeUnit.SECONDS)).isTrue();
        for (int attempt = 0; attempt < 100 && task.getState() != FillTask.State.COMPLETED;
             attempt++) { Thread.sleep(20); }
        assertThat(task.getState()).isEqualTo(FillTask.State.COMPLETED);
        verify(mutations, never()).fillEmpty(eq(alice), eq(INSTANCE), eq("qso-1"),
            any(String.class), any(QsoFields.class), any(String.class), any(Instant.class), eq(false));
    }

    @Test
    void differentAuthorizedCallerContinuesUsingOriginalRunnerAndStartedItemTime() throws InterruptedException {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        Instant startedAt = Instant.parse("2026-10-23T12:00:00Z");
        FillTask task = pausedTask("fill-original-runner", identity);
        FillItem item = startedItem(task, startedAt);
        qsos.put("qso-1", qso("qso-1", INSTANCE, false, null));
        when(callsigns.requireOperation(bob, INSTANCE, PermissionNode.P02))
            .thenReturn(Mono.just(mock(CallsignInstance.class)));
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(access.actorFor("bob")).thenReturn(Mono.just(bob));
        when(client.fetch(eq(User.class), any(String.class))).thenAnswer(call ->
            Mono.just(user(call.getArgument(1), identity)));
        var applied = new CountDownLatch(1);
        when(client.update(any(FillItem.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            FillItem updated = call.getArgument(0);
            if (updated.getState() == FillItem.State.APPLIED) { applied.countDown(); }
            return updated;
        }));
        when(mutations.recover(alice, INSTANCE, "qso-1", item.getMetadata().getName()))
            .thenReturn(Mono.just(new QsoImportMutations.FillResult("qso-1", List.of("myCity"), true)));

        service.resume(bob, INSTANCE, task.getMetadata().getName(), 1L).block();

        assertThat(applied.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(task.getRunner()).isEqualTo("alice");
        assertThat(task.getRunnerIdentity()).isEqualTo(identity);
        assertThat(item.getActor()).isEqualTo("alice");
        assertThat(item.getActorIdentity()).isEqualTo(identity);
        assertThat(item.getAttemptedAt()).isEqualTo(startedAt);
        assertThat(item.getState()).isEqualTo(FillItem.State.APPLIED);
        verify(mutations, never()).recover(eq(bob), eq(INSTANCE), eq("qso-1"), eq(item.getMetadata().getName()));
    }

    @Test
    void originalRunnerWithoutP02CannotBeReplacedByAuthorizedCaller() {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        FillTask task = pausedTask("fill-revoked-runner", identity);
        when(callsigns.requireOperation(bob, INSTANCE, PermissionNode.P02))
            .thenReturn(Mono.just(mock(CallsignInstance.class)));
        when(callsigns.requireOperation(alice, INSTANCE, PermissionNode.P02))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "P02已撤销")));
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(client.fetch(eq(User.class), any(String.class))).thenAnswer(call ->
            Mono.just(user(call.getArgument(1), identity)));

        assertThatThrownBy(() -> service.resume(bob, INSTANCE, task.getMetadata().getName(), 1L).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(error.getReason()).contains("原执行者").contains("恢复权限");
            });
        assertThat(task.getRunner()).isEqualTo("alice");
        assertThat(task.getState()).isEqualTo(FillTask.State.PAUSED);
        verify(client, never()).update(any(FillTask.class));
    }

    @Test
    void recreatedOriginalUsernameCannotResumeUnderNewAccountIdentity() {
        Instant identity = Instant.parse("2026-10-01T00:00:00Z");
        FillTask task = pausedTask("fill-recreated-runner", identity);
        when(callsigns.requireOperation(bob, INSTANCE, PermissionNode.P02))
            .thenReturn(Mono.just(mock(CallsignInstance.class)));
        when(access.actorFor("alice")).thenReturn(Mono.just(alice));
        when(client.fetch(User.class, "alice"))
            .thenReturn(Mono.just(user("alice", Instant.parse("2026-10-22T00:00:00Z"))));
        when(client.fetch(User.class, "bob")).thenReturn(Mono.just(user("bob", identity)));

        assertThatThrownBy(() -> service.resume(bob, INSTANCE, task.getMetadata().getName(), 1L).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
                assertThat(error.getReason()).contains("原执行者").contains("身份");
            });
        assertThat(task.getRunner()).isEqualTo("alice");
        assertThat(task.getState()).isEqualTo(FillTask.State.PAUSED);
        verify(client, never()).update(any(FillTask.class));
    }

    private FillTask pausedTask(String id, Instant identity) {
        var task = new FillTask();
        task.setMetadata(RequestIdentity.metadata(id));
        task.getMetadata().setVersion(1L);
        task.setSpec(new FillTask.Spec(INSTANCE, "digest",
            new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, List.of("qso-1")),
            FillPatch.parse(Map.of("myCity", "北京")), "纸质日志", false,
            List.of("qso-1"), "alice", identity));
        task.setState(FillTask.State.PAUSED);
        task.setRunner("alice");
        task.setRunnerIdentity(identity);
        tasks.put(id, task);
        return task;
    }

    private FillItem startedItem(FillTask task, Instant startedAt) {
        var item = new FillItem();
        String itemId = "qso-fill-item-" + UUID.nameUUIDFromBytes(
            (task.getMetadata().getName() + ":qso-1").getBytes(StandardCharsets.UTF_8));
        item.setMetadata(RequestIdentity.metadata(itemId));
        item.setSpec(new FillItem.Spec(task.getMetadata().getName(), INSTANCE, 1, "qso-1", List.of(), null));
        item.setState(FillItem.State.READY);
        item.setActor("alice");
        item.setActorIdentity(task.getRunnerIdentity());
        item.setAttemptedAt(startedAt);
        items.put(itemId, item);
        return item;
    }

    private static User user(String name, Instant createdAt) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(name));
        user.getMetadata().setCreationTimestamp(createdAt);
        user.setSpec(new User.UserSpec());
        return user;
    }

    private static FillModels.Create create(List<String> ids) {
        return new FillModels.Create(UUID.randomUUID().toString(),
            new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, ids),
            Map.of("myCity", "北京"), "操作者核实的纸质日志第 10 页", false);
    }

    private static Qso qso(String id, String callsignId, boolean deleted, String city) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.setSpec(new Qso.Spec(callsignId, "activity-a",
            new QsoFields(LocalDate.of(2026, 10, 23), "12:34", "B1ABC", "JA1ABC",
                "SSB", "20m", null, city, null, "Tokyo", null, null,
                null, null, null, null, null, null, null, null, null),
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        qso.setDeleted(deleted);
        return qso;
    }
}
