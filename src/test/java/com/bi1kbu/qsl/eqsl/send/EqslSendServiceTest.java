package com.bi1kbu.qsl.eqsl.send;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
import com.bi1kbu.qsl.eqsl.card.EqslQsoSource;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import org.springframework.data.domain.Sort;

class EqslSendServiceTest extends EqslSendFixture {
    final EqslSendWorker lifecycle = mock(EqslSendWorker.class);
    final EqslSendService service = service(lifecycle);
    @BeforeEach void lifecycle() {
        when(lifecycle.session()).thenReturn("current-session"); when(lifecycle.available()).thenReturn(true);
        when(lifecycle.identity(any(Actor.class))).thenReturn(Mono.just(NOW));
        when(lifecycle.runner(any(EqslSendTask.class))).thenReturn(Mono.just(actor));
    }

    @Test void prepareFreezesContentsAndReplaysWithoutReadingChangedSources() {
        var command = build(); var created = service.prepareBuild(actor, "scope", command).block();
        assertThat(created.state()).isEqualTo(EqslSendTask.State.DRAFT);
        when(sources.read(any(), anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("source changed")));
        assertThat(service.prepareBuild(actor, "scope", command).block()).isEqualTo(created);
        var item = service.items(actor, "scope", created.taskId(), 1, 20).block().items().getFirst();
        assertThat(item.qso().stationCallsign()).isEqualTo("BI1KBU/P");
        assertThat(item.subject()).isNull();
        assertThat(item.recipientAddress()).isNull();
        verify(mail, never()).snapshot(any(), anyString(), anyString());
        assertThatThrownBy(() -> service.prepareBuild(actor, "scope", new EqslSendModels.Build(command.requestId(),
            command.imageTemplateId(), List.of("another-qso"))).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(events).hasSize(1); verify(lifecycle, never()).launch(anyString());
    }

    @Test void readOnlyCardAccessCannotReadPrivateTaskContentThroughOtherEndpoints() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.defer(() -> Mono.error(new AssertionError("无操作权限时不应订阅任务存储查询"))));
        when(callsigns.requireCardContinuation(actor, "scope"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅卡片操作及管理可查看发送任务")));
        List<Runnable> requests = List.of(
            () -> service.list(actor, "scope", 1, 20).block(),
            () -> service.get(actor, "scope", draft.taskId()).block(),
            () -> service.items(actor, "scope", draft.taskId(), 1, 20).block(),
            () -> service.preview(actor, "scope", draft.taskId(), 1).block(),
            () -> service.cancelBuild(actor, "scope", draft.taskId(), version(draft)).block());
        requests.forEach(request -> assertThatThrownBy(request::run)
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(403)));
        assertThat(((EqslSendTask) objects.get(draft.taskId())).getState()).isEqualTo(EqslSendTask.State.DRAFT);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void cancellingDraftKeepsPlanAndDoesNotStartWorker() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        assertThat(draft.canCancel()).isTrue();
        var result = service.cancelBuild(actor, "scope", draft.taskId(), version(draft)).block();
        assertThat(result.state()).isEqualTo(EqslSendTask.State.CANCELLED);
        assertThat(result.canCancel() || result.canConfirm() || result.canContinue()).isFalse();
        assertThat(result.counts().waiting()).isZero();
        assertThat(result.counts().skipped()).isEqualTo(1);
        assertThat(service.items(actor, "scope", draft.taskId(), 1, 100).block().items()).singleElement()
            .satisfies(item -> {
                assertThat(item.state()).isEqualTo(EqslSendItem.State.SKIPPED);
                assertThat(item.reason()).contains("任务已取消");
                assertThat(item.cardId()).isNull();
            });
        assertThatThrownBy(() -> service.resume(actor, "scope", draft.taskId(), version(result)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(events.get(draft.taskId() + ":cancel").actor()).isEqualTo(actor.username());
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void cancellingPausedBuildPreservesACommittedCardEvenWhenTheReceiptWasInterrupted() {
        var saved = task("paused-build", 2, false);
        saved.setState(EqslSendTask.State.PAUSED);
        objects.put("paused-build", copy(saved));
        String cardId = EqslSendStore.cardId("paused-build", 1);
        card(cardId, "qso-1");
        var paused = service.get(actor, "scope", "paused-build").block();
        var result = service.cancelBuild(actor, "scope", "paused-build", version(paused)).block();
        assertThat(result.counts().generated()).isEqualTo(1);
        assertThat(result.counts().skipped()).isEqualTo(1);
        var rows = service.items(actor, "scope", "paused-build", 1, 100).block().items();
        assertThat(rows).extracting(EqslSendModels.ItemView::state)
            .containsExactly(EqslSendItem.State.GENERATED, EqslSendItem.State.SKIPPED);
        assertThat(rows.getFirst().cardId()).isEqualTo(cardId);
        assertThat(cardObjects.get(cardId).getVoided()).isFalse();
    }

    @Test void cancellationRemainsTerminalIfOnlyItsAuditNeedsRecovery() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        auditFailAction = "CANCEL";
        assertThatThrownBy(() -> service.cancelBuild(actor, "scope", draft.taskId(), version(draft)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        var current = service.get(actor, "scope", draft.taskId()).block();
        assertThat(current.state()).isEqualTo(EqslSendTask.State.CANCELLED);
        assertThat(current.auditPending()).isTrue();
        auditFailAction = null;
        var recovered = service.retryAudit(actor, "scope", draft.taskId()).block();
        assertThat(recovered.state()).isEqualTo(EqslSendTask.State.CANCELLED);
        assertThat(recovered.auditPending()).isFalse();
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void activeFullyProcessedAndSendTasksCannotBeCancelled() {
        var active = task("in-flight", 1, false);
        active.setState(EqslSendTask.State.PAUSED);
        objects.put("in-flight", copy(active));
        when(lifecycle.active("in-flight")).thenReturn(true);
        assertCancelConflict("in-flight");

        var finished = task("done", 1, false);
        finished.setState(EqslSendTask.State.COMPLETED);
        objects.put("done", copy(finished));
        assertCancelConflict("done");
        finished.setState(EqslSendTask.State.PAUSED);
        objects.put("done", copy(finished));
        store.saveItem(finished, 1, EqslSendItem.State.SKIPPED, null, null, "通联已变更").block();
        assertCancelConflict("done");

        var send = task("send", 1, true);
        send.setState(EqslSendTask.State.DRAFT);
        objects.put("send", copy(send));
        assertCancelConflict("send");
    }

    private void assertCancelConflict(String id) {
        var view = service.get(actor, "scope", id).block();
        assertThat(view.canCancel()).isFalse();
        assertThatThrownBy(() -> service.cancelBuild(actor, "scope", id, version(view)).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(service.get(actor, "scope", id).block().state()).isEqualTo(view.state());
    }

    @Test void prepareAuditFailureReplaysOriginalCommandAndDoesNotCreateSecondTask() {
        var command = build(); auditFails = true;
        assertThatThrownBy(() -> service.prepareBuild(actor, "scope", command).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(objects.values().stream().filter(EqslSendTask.class::isInstance)).hasSize(1);
        auditFails = false; var replay = service.prepareBuild(actor, "scope", command).block();
        assertThat(replay.auditPending()).isFalse(); assertThat(events).hasSize(1);
        assertThat(objects.values().stream().filter(EqslSendTask.class::isInstance)).hasSize(1);
    }

    @Test void firstConfirmerBecomesRunnerAndChangedQsoIsSkippedBeforeLaunch() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        when(sources.verifyAndCommit(any(), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenReturn(Mono.error(new EqslQsoSource.SourceChanged("通联已改变")));
        var confirmer = new Actor("bob", false, false, true);
        service.confirm(confirmer, "scope", draft.taskId(), confirmation(draft, null)).block();
        var task = (EqslSendTask) objects.get(draft.taskId());
        assertThat(task.getSpec().createdBy()).isEqualTo("alice"); assertThat(task.getRunner()).isEqualTo("bob");
        assertThat(task.getRunnerIdentity()).isEqualTo(NOW);
        assertThat(store.item(draft.taskId(), 1).block().getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        verify(lifecycle).launch(draft.taskId());
    }

    @Test void confirmationFreezesExplicitSelectionAndSkipsUnselectedPlans() {
        var draft = service.prepareBuild(actor, "scope", new EqslSendModels.Build(UUID.randomUUID().toString(),
            template.templateId(), List.of("qso-1", "qso-2", "qso-3"))).block();
        var result = service.confirm(actor, "scope", draft.taskId(), confirmation(draft, List.of(3L, 1L))).block();
        var rows = service.items(actor, "scope", draft.taskId(), 1, 100).block().items();
        assertThat(rows).extracting(EqslSendModels.ItemView::state)
            .containsExactly(EqslSendItem.State.WAITING, EqslSendItem.State.SKIPPED, EqslSendItem.State.WAITING);
        assertThat(rows.get(1).reason()).contains("未勾选");
        assertThat(result.counts().waiting()).isEqualTo(2);
        assertThat(result.counts().skipped()).isEqualTo(1);
        verify(sources, never()).verifyAndCommit(any(), anyString(), eq(qso("qso-2")), any(Supplier.class));
        assertThat(events.get(draft.taskId() + ":confirm").changes()).anySatisfy(change ->
            assertThat(change).isEqualTo(new com.bi1kbu.qsl.audit.AuditEvent.Change("selectedItemNumbers", null, "[1, 3]")));
    }

    @Test void pendingBuildsOnlyIncludeUnprocessedItemsFromOpenBuildTasks() {
        var draft = service.prepareBuild(actor, "scope", new EqslSendModels.Build(UUID.randomUUID().toString(),
            template.templateId(), List.of("qso-draft"))).block();
        var started = service.prepareBuild(actor, "scope", new EqslSendModels.Build(UUID.randomUUID().toString(),
            template.templateId(), List.of("qso-waiting", "qso-unselected", "qso-skipped", "qso-generated"))).block();
        when(lifecycle.active(started.taskId())).thenReturn(true);
        service.confirm(actor, "scope", started.taskId(), confirmation(started, List.of(1L, 3L, 4L))).block();
        var running = (EqslSendTask) objects.get(started.taskId());
        store.saveItem(running, 3, EqslSendItem.State.SKIPPED, null, null, "通联已改变").block();
        store.saveItem(running, 4, EqslSendItem.State.GENERATED, "built", null, null).block();
        task("send-only", 1, true);
        service.prepareBuild(actor, "another-scope", new EqslSendModels.Build(UUID.randomUUID().toString(),
            template.templateId(), List.of("qso-other-instance"))).block();
        assertThat(operations.run(() -> service.pendingBuilds("scope", Set.of())).block()).containsExactlyInAnyOrderEntriesOf(Map.of(
            "qso-draft", new EqslSendModels.PendingBuild(draft.taskId(), EqslSendTask.State.DRAFT),
            "qso-waiting", new EqslSendModels.PendingBuild(started.taskId(), EqslSendTask.State.RUNNING)));

        when(lifecycle.active(started.taskId())).thenReturn(false);
        assertThat(operations.run(() -> service.pendingBuilds("scope", Set.of("qso-waiting", "qso-unselected"))).block())
            .containsExactlyEntriesOf(Map.of("qso-waiting", new EqslSendModels.PendingBuild(started.taskId(), EqslSendTask.State.PAUSED)));
        service.cancelBuild(actor, "scope", draft.taskId(), version(draft)).block();
        assertThat(operations.run(() -> service.pendingBuilds("scope", Set.of("qso-draft"))).block()).isEmpty();
    }

    @Test void invalidSelectionsLeaveTheBuildDraftUnchanged() {
        var draft = service.prepareBuild(actor, "scope", new EqslSendModels.Build(UUID.randomUUID().toString(),
            template.templateId(), List.of("qso-1", "qso-2"))).block();
        for (var numbers : List.<List<Long>>of(List.of(), List.of(1L, 1L), List.of(0L), List.of(3L),
                java.util.Arrays.asList(1L, null))) {
            assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), confirmation(draft, numbers)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                    error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        assertThat(service.get(actor, "scope", draft.taskId()).block()).isEqualTo(draft);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void finalConfirmRechecksNewCardPermissionAfterSourceValidation() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        when(sources.verifyAndCommit(any(), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenAnswer(call -> { blocked = true; return Mono.just(true); });
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), confirmation(draft, null)).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(((EqslSendTask) objects.get(draft.taskId())).getState()).isEqualTo(EqslSendTask.State.DRAFT);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void concurrentDraftWhoseQsoNowHasCardIsSkippedWithoutCreatingOrSendingAgain() {
        var first = service.prepareBuild(actor, "scope", build()).block();
        var second = service.prepareBuild(actor, "scope", build()).block();
        assertThat(first.taskId()).isNotEqualTo(second.taskId());
        when(cards.requireNoCurrent("scope", "qso-1")).thenReturn(Mono.error(new EqslCardService.CurrentCardExists()));
        service.confirm(actor, "scope", second.taskId(), confirmation(second, null)).block();
        var receipt = store.item(second.taskId(), 1).block();
        assertThat(receipt.getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        assertThat(receipt.getReason()).contains("已有有效电子卡"); assertThat(receipt.getCardId()).isNull();
        assertThat(((EqslSendTask) objects.get(first.taskId())).getState()).isEqualTo(EqslSendTask.State.DRAFT);
        assertThat(gateway.sent).isZero();
    }

    @Test void staleVersionAndMissingRevisionCannotConfirmOrPause() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), new EqslSendModels.Confirm(draft.version() - 1, draft.businessRevision(), null)).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), new EqslSendModels.Confirm(draft.version(), null, null)).block())
            .isInstanceOf(ResponseStatusException.class);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void crossInstanceAndRevokedReadsCannotExposeRecipientOrPreview() {
        var draft = service.prepareBuild(actor, "scope", build()).block();
        assertThatThrownBy(() -> service.items(actor, "different-scope", draft.taskId(), 1, 20).block()).isInstanceOf(ResponseStatusException.class);
        revoked = true;
        assertThatThrownBy(() -> service.preview(actor, "scope", draft.taskId(), 1).block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.get(actor, "scope", draft.taskId()).block()).isInstanceOf(ResponseStatusException.class);
    }

    @Test void taskListUsesOnlyRequestedStoragePageAndPreservesTotalAndFailures() {
        var task = task("paged", 1, true);
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(2, 5, 42, List.of(task))));
        var result = service.list(actor, "scope", 2, 5).block();
        assertThat(result.total()).isEqualTo(42); assertThat(result.page()).isEqualTo(2);
        assertThat(result.items()).singleElement().extracting(EqslSendModels.TaskView::taskId).isEqualTo("paged");
        verify(client, never()).listAll(eq(EqslSendTask.class), any(ListOptions.class), any(Sort.class));
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> service.list(actor, "scope", 1, 20).block()).hasMessage("storage unavailable");
    }

    @Test void blockedExistingCardResendUsesFrozenSnapshotAndCurrentMailTemplate() {
        var card = card("original", "qso-original"); blocked = true;
        var draft = service.resend(actor, "scope", "original", new EqslSendModels.Resend(UUID.randomUUID().toString(), 1L,
            card.getBusinessRevision(), mailTemplate.templateId(), "recipient@example.com", false)).block();
        assertThat(draft.canConfirm()).isTrue();
        assertThat(service.preview(actor, "scope", draft.taskId(), 1).block()).containsExactly(1, 2, 3);
        verify(sources, never()).read(any(), anyString(), anyString());
        verify(templates, never()).renderSnapshot(any(), any());
    }

    @Test void batchSendPreparesOnlyExistingCardSnapshotsAndTheirMail() {
        var first = card("made-first", "qso-1");
        var second = card("made-second", "qso-2");
        var input = new EqslSendModels.Send(UUID.randomUUID().toString(), mailTemplate.templateId(), List.of(
            new EqslSendModels.CardSelection("made-first", 1L, first.getBusinessRevision(), "first@example.com", false),
            new EqslSendModels.CardSelection("made-second", 1L, second.getBusinessRevision(), "second@example.com", false)));
        var draft = service.prepareSend(actor, "scope", input).block();
        assertThat(draft.kind()).isEqualTo(EqslSendTask.Kind.SEND);
        assertThat(draft.counts().total()).isEqualTo(2);
        var planned = ((EqslSendTask) objects.get(draft.taskId())).getSpec().plan();
        assertThat(planned).extracting(EqslSendTask.Plan::existingSnapshot)
            .containsExactly(first.getCurrentSnapshot(), second.getCurrentSnapshot());
        assertThat(service.prepareSend(actor, "scope", input).block()).isEqualTo(draft);
        assertThat(service.preview(actor, "scope", draft.taskId(), 2).block()).containsExactly(1, 2, 3);
        verify(images).read(second.getCurrentSnapshot().png());
        verify(templates, never()).renderSnapshot(any(), any());
        verify(sources, never()).read(any(), anyString(), anyString());
    }

    @Test void confirmRechecksUnknownRiskEvenForAnOlderResendDraft() {
        var card = card("risk", "qso-risk");
        var draft = service.resend(actor, "scope", "risk", new EqslSendModels.Resend(UUID.randomUUID().toString(), 1L,
            card.getBusinessRevision(), mailTemplate.templateId(), "recipient@example.com", false)).block();
        when(cards.requireDuplicateRisk(any(EqslCard.class), eq(false))).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "须确认可能重复")));
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), confirmation(draft, null)).block()).isInstanceOf(ResponseStatusException.class);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void continuationRecoversUnknownOnceAndKeepsAcceptedAttemptImmutable() {
        var task = task("continue", 2, true); task.setState(EqslSendTask.State.PAUSED); objects.put("continue", copy(task));
        attempt(task, 1, EqslSendAttempt.State.SENDING); var accepted = attempt(task, 2, EqslSendAttempt.State.ACCEPTED);
        String original = run.halo.app.infra.utils.JsonUtils.objectToJson(accepted);
        var view = service.get(actor, "scope", "continue").block(); service.resume(actor, "scope", "continue", version(view)).block();
        assertThat(store.attempt("continue", 1).block().getState()).isEqualTo(EqslSendAttempt.State.UNKNOWN);
        assertThat(run.halo.app.infra.utils.JsonUtils.objectToJson(store.attempt("continue", 2).block())).isEqualTo(original);
        assertThat(store.item("continue", 2).block().getState()).isEqualTo(EqslSendItem.State.ACCEPTED);
        verify(lifecycle).launch("continue"); assertThat(gateway.sent).isZero();
    }

    @Test void savedAttemptOutranksMissingItemAndPreviewUsesOriginalPngAfterCardRebuild() {
        var task = task("original-png", 1, true); var failed = attempt(task, 1, EqslSendAttempt.State.FAILED);
        var originalSnapshot = failed.getSpec().cardSnapshot();
        var card = cardObjects.get("card-1"); card.retainCurrentSnapshot();
        card.setCurrentSnapshot(new EqslCard.Snapshot("later-snapshot", "later", originalSnapshot.qso(), template,
            new EqslCard.Png(new com.bi1kbu.qsl.card.CardImage("new", "/upload/new.png"), "b".repeat(64), 3), "alice", NOW));
        var item = service.items(actor, "scope", "original-png", 1, 20).block().items().getFirst();
        assertThat(item.state()).isEqualTo(EqslSendItem.State.FAILED);
        assertThat(item.image().attachmentName()).isEqualTo(originalSnapshot.png().image().attachmentName());
        assertThat(service.preview(actor, "scope", "original-png", 1).block()).containsExactly(1, 2, 3);
        verify(images).read(originalSnapshot.png()); verify(templates, never()).renderSnapshot(any(), any());
    }

    @Test void preparingMoreThanOneHundredOrDuplicateQsosFailsBeforeAnyWrite() {
        var over = java.util.stream.IntStream.range(0, 101).mapToObj(n -> "qso-" + n).toList();
        assertThatThrownBy(() -> service.prepareBuild(actor, "scope", new EqslSendModels.Build(UUID.randomUUID().toString(), "image", over)).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.prepareBuild(actor, "scope", new EqslSendModels.Build(UUID.randomUUID().toString(), "image",
            List.of("same", "same"))).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThat(objects.values().stream().filter(EqslSendTask.class::isInstance)).isEmpty();
    }

    @ParameterizedTest @NullAndEmptySource
    @ValueSource(strings = {"bad", "a@example.com,b@example.com", "Friends:a@example.com;", "Name <a@example.com>", "a@example.com\r\nBcc:b@example.com", "\r\na@example.com", "a@example.com\n"})
    void invalidRecipientCannotEnterSnapshotAndIsNotReflectedInError(String input) {
        assertThatThrownBy(() -> EqslSendService.validateRecipient(input)).isInstanceOf(ResponseStatusException.class)
            .hasMessageNotContaining("example.com").hasNoCause();
    }
    @Test void singleRecipientPreservesAddressCaseAndAllowsSurroundingSpaces() {
        assertThat(EqslSendService.validateRecipient("  Radio.Operator+QSL@Example.com  ")).isEqualTo("Radio.Operator+QSL@Example.com");
    }

    private EqslSendModels.Build build() {
        return new EqslSendModels.Build(UUID.randomUUID().toString(), template.templateId(), List.of("qso-1"));
    }
    private static EqslSendModels.Version version(EqslSendModels.TaskView value) { return new EqslSendModels.Version(value.version(), value.businessRevision()); }
    private static EqslSendModels.Confirm confirmation(EqslSendModels.TaskView task, List<Long> selected) {
        return new EqslSendModels.Confirm(task.version(), task.businessRevision(), selected);
    }
}
