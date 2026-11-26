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
        var command = create(); var created = service.create(actor, "scope", command).block();
        assertThat(created.state()).isEqualTo(EqslSendTask.State.DRAFT);
        when(sources.read(any(), anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("source changed")));
        assertThat(service.create(actor, "scope", command).block()).isEqualTo(created);
        var item = service.items(actor, "scope", created.taskId(), 1, 20).block().items().getFirst();
        assertThat(item.qso().stationCallsign()).isEqualTo("BI1KBU/P"); assertThat(item.subject()).isEqualTo("通联确认");
        assertThat(item.recipientAddress()).isEqualTo("recipient@example.com");
        assertThatThrownBy(() -> service.create(actor, "scope", new EqslSendModels.Create(command.requestId(), command.imageTemplateId(), command.mailTemplateId(),
            List.of(new EqslSendModels.Selection("qso-1", "changed@example.com")))).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(events).hasSize(1); verify(lifecycle, never()).launch(anyString());
    }

    @Test void readOnlyCardAccessCannotReadPrivateTaskContentThroughOtherEndpoints() {
        var draft = service.create(actor, "scope", create()).block();
        when(client.listBy(eq(EqslSendTask.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.defer(() -> Mono.error(new AssertionError("无操作权限时不应订阅任务存储查询"))));
        when(callsigns.requireCardContinuation(actor, "scope"))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "仅卡片操作及管理可查看发送任务")));
        List<Runnable> requests = List.of(
            () -> service.list(actor, "scope", 1, 20).block(),
            () -> service.get(actor, "scope", draft.taskId()).block(),
            () -> service.items(actor, "scope", draft.taskId(), 1, 20).block(),
            () -> service.preview(actor, "scope", draft.taskId(), 1).block());
        requests.forEach(request -> assertThatThrownBy(request::run)
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(403)));
        assertThat(((EqslSendTask) objects.get(draft.taskId())).getState()).isEqualTo(EqslSendTask.State.DRAFT);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void prepareAuditFailureReplaysOriginalCommandAndDoesNotCreateSecondTask() {
        var command = create(); auditFails = true;
        assertThatThrownBy(() -> service.create(actor, "scope", command).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(objects.values().stream().filter(EqslSendTask.class::isInstance)).hasSize(1);
        auditFails = false; var replay = service.create(actor, "scope", command).block();
        assertThat(replay.auditPending()).isFalse(); assertThat(events).hasSize(1);
        assertThat(objects.values().stream().filter(EqslSendTask.class::isInstance)).hasSize(1);
    }

    @Test void firstConfirmerBecomesRunnerAndChangedQsoIsSkippedBeforeLaunch() {
        var draft = service.create(actor, "scope", create()).block();
        when(sources.verifyAndCommit(any(), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenReturn(Mono.error(new EqslQsoSource.SourceChanged("通联已改变")));
        var confirmer = new Actor("bob", false, false, true);
        service.confirm(confirmer, "scope", draft.taskId(), version(draft)).block();
        var task = (EqslSendTask) objects.get(draft.taskId());
        assertThat(task.getSpec().createdBy()).isEqualTo("alice"); assertThat(task.getRunner()).isEqualTo("bob");
        assertThat(task.getRunnerIdentity()).isEqualTo(NOW);
        assertThat(store.item(draft.taskId(), 1).block().getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        verify(lifecycle).launch(draft.taskId());
    }

    @Test void finalConfirmRechecksNewCardPermissionAfterSourceValidation() {
        var draft = service.create(actor, "scope", create()).block();
        when(sources.verifyAndCommit(any(), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenAnswer(call -> { blocked = true; return Mono.just(true); });
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), version(draft)).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(((EqslSendTask) objects.get(draft.taskId())).getState()).isEqualTo(EqslSendTask.State.DRAFT);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void concurrentDraftWhoseQsoNowHasCardIsSkippedWithoutCreatingOrSendingAgain() {
        var first = service.create(actor, "scope", create()).block();
        var second = service.create(actor, "scope", create()).block();
        assertThat(first.taskId()).isNotEqualTo(second.taskId());
        when(cards.requireNoCurrent("scope", "qso-1")).thenReturn(Mono.error(new EqslCardService.CurrentCardExists()));
        service.confirm(actor, "scope", second.taskId(), version(second)).block();
        var receipt = store.item(second.taskId(), 1).block();
        assertThat(receipt.getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        assertThat(receipt.getReason()).contains("已有有效电子卡"); assertThat(receipt.getCardId()).isNull();
        assertThat(((EqslSendTask) objects.get(first.taskId())).getState()).isEqualTo(EqslSendTask.State.DRAFT);
        assertThat(gateway.sent).isZero();
    }

    @Test void staleVersionAndMissingRevisionCannotConfirmOrPause() {
        var draft = service.create(actor, "scope", create()).block();
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), new EqslSendModels.Version(draft.version() - 1, draft.businessRevision())).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), new EqslSendModels.Version(draft.version(), null)).block())
            .isInstanceOf(ResponseStatusException.class);
        verify(lifecycle, never()).launch(anyString());
    }

    @Test void crossInstanceAndRevokedReadsCannotExposeRecipientOrPreview() {
        var draft = service.create(actor, "scope", create()).block();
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

    @Test void confirmRechecksUnknownRiskEvenForAnOlderResendDraft() {
        var card = card("risk", "qso-risk");
        var draft = service.resend(actor, "scope", "risk", new EqslSendModels.Resend(UUID.randomUUID().toString(), 1L,
            card.getBusinessRevision(), mailTemplate.templateId(), "recipient@example.com", false)).block();
        when(cards.requireDuplicateRisk(any(EqslCard.class), eq(false))).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "须确认可能重复")));
        assertThatThrownBy(() -> service.confirm(actor, "scope", draft.taskId(), version(draft)).block()).isInstanceOf(ResponseStatusException.class);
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
        var over = java.util.stream.IntStream.range(0, 101).mapToObj(n -> new EqslSendModels.Selection("qso-" + n, "a@example.com")).toList();
        assertThatThrownBy(() -> service.create(actor, "scope", new EqslSendModels.Create(UUID.randomUUID().toString(), "image", "mail", over)).block())
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.create(actor, "scope", new EqslSendModels.Create(UUID.randomUUID().toString(), "image", "mail",
            List.of(new EqslSendModels.Selection("same", "a@example.com"), new EqslSendModels.Selection("same", "b@example.com")))).block())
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

    private EqslSendModels.Create create() {
        return new EqslSendModels.Create(UUID.randomUUID().toString(), template.templateId(), mailTemplate.templateId(),
            List.of(new EqslSendModels.Selection("qso-1", "recipient@example.com")));
    }
    private static EqslSendModels.Version version(EqslSendModels.TaskView value) { return new EqslSendModels.Version(value.version(), value.businessRevision()); }
}
