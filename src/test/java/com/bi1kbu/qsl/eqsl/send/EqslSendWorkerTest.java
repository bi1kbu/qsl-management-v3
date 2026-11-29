package com.bi1kbu.qsl.eqsl.send;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
import com.bi1kbu.qsl.eqsl.card.EqslQsoSource;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.infra.utils.JsonUtils;
import tools.jackson.databind.json.JsonMapper;

class EqslSendWorkerTest extends EqslSendFixture {
    @BeforeEach void startWorker() { worker.start(); }
    @AfterEach void stopWorker() { worker.stop(); }

    @Test void acceptedReceiptSurvivesMissingItemAndNeverSendsAgain() {
        var task = task("accepted", 1, true);
        var prior = attempt(task, 1, EqslSendAttempt.State.ACCEPTED); prior.setAcceptedAt(NOW); objects.put(prior.getMetadata().getName(), copy(prior));
        assertThat(worker.step("accepted").block()).isTrue();
        assertThat(store.item("accepted", 1).block().getState()).isEqualTo(EqslSendItem.State.ACCEPTED);
        assertThat(worker.step("accepted").block()).isFalse();
        assertThat(gateway.sent).isZero(); assertThat(gateway.preparations).isZero();
        assertThat(((EqslSendTask) objects.get("accepted")).getState()).isEqualTo(EqslSendTask.State.COMPLETED);
    }

    @Test void interruptedSendingBecomesUnknownWithoutAutomaticRetry() {
        var task = task("interrupted", 1, true); attempt(task, 1, EqslSendAttempt.State.SENDING);
        worker.step("interrupted").block();
        assertThat(store.attempt("interrupted", 1).block().getState()).isEqualTo(EqslSendAttempt.State.UNKNOWN);
        assertThat(store.item("interrupted", 1).block().getState()).isEqualTo(EqslSendItem.State.UNKNOWN);
        assertThat(gateway.sent).isZero();
    }

    @Test void failedAndUnknownMessagesDoNotStopOtherConfirmedItems() {
        task("batch", 3, true);
        gateway.results.add(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.FAILED, EqslSmtpSender.Reason.SMTP_REJECTED, 550, null, false));
        gateway.results.add(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.UNKNOWN, EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN, null, null, false));
        assertThat(worker.step("batch").block()).isTrue();
        assertThat(worker.step("batch").block()).isTrue();
        assertThat(worker.step("batch").block()).isTrue();
        assertThat(worker.step("batch").block()).isFalse();
        assertThat(gateway.sent).isEqualTo(3);
        assertThat(store.item("batch", 1).block().getState()).isEqualTo(EqslSendItem.State.FAILED);
        assertThat(store.item("batch", 2).block().getState()).isEqualTo(EqslSendItem.State.UNKNOWN);
        assertThat(store.item("batch", 3).block().getState()).isEqualTo(EqslSendItem.State.ACCEPTED);
    }

    @Test void connectionFailureRetainsFailedReceiptAndStopsBeforeNextItem() {
        task("connection", 2, true);
        gateway.results.add(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.FAILED, EqslSmtpSender.Reason.CONNECTION_FAILED, null, null, false));
        assertThatThrownBy(() -> worker.step("connection").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(store.item("connection", 1).block().getState()).isEqualTo(EqslSendItem.State.FAILED);
        assertThat(store.item("connection", 2).block()).isNull(); assertThat(gateway.sent).isEqualTo(1);
    }

    @Test void invalidConfigurationDoesNotCreateAttemptOrCard() {
        task("configuration", 1, true); gateway.unavailable = true;
        assertThatThrownBy(() -> worker.step("configuration").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(store.attempt("configuration", 1).block()).isNull(); assertThat(gateway.sent).isZero();
    }

    @Test void buildPersistsOnePublicPngWithoutMailAndSendUsesThatAttachment() {
        var build = task("build-png", 1, false);
        gateway.unavailable = true;
        byte[] rendered = {4, 5, 6};
        var png = new EqslCard.Png(new CardImage("public-png", "/upload/public.png"), "a".repeat(64), rendered.length);
        when(images.save(eq(actor), anyString(), eq(build.getSpec().plan().getFirst().qso()), any(byte[].class))).thenAnswer(call -> {
            assertThat((byte[]) call.getArgument(3)).containsExactly(rendered);
            return Mono.just(png);
        });
        when(cards.commitNew(eq(actor), eq("scope"), anyString(), any(EqslCard.Snapshot.class))).thenAnswer(call -> {
            EqslCard.Snapshot snapshot = call.getArgument(3);
            var saved = card(call.getArgument(2), snapshot.qso().qsoId());
            saved.setCurrentSnapshot(snapshot);
            return Mono.just(saved);
        });
        assertThat(worker.step("build-png").block()).isTrue();
        assertThat(worker.step("build-png").block()).isFalse();
        var item = store.item("build-png", 1).block();
        var saved = cardObjects.get(item.getCardId());
        assertThat(item.getState()).isEqualTo(EqslSendItem.State.GENERATED);
        assertThat(saved.getCurrentSnapshot().png()).isEqualTo(png);
        assertThat(store.attempt("build-png", 1).block()).isNull();
        assertThat(gateway.preparations).isZero();

        var outgoing = task("send-png", 1, true);
        var plan = outgoing.getSpec().plan().getFirst();
        var snapshot = saved.getCurrentSnapshot();
        outgoing.setSpec(new EqslSendTask.Spec("scope", "digest", List.of(new EqslSendTask.Plan(1, snapshot.qso(), snapshot.template(),
            plan.mailTemplate(), plan.recipientAddress(), plan.subject(), plan.body(), plan.missingFields(),
            saved.getMetadata().getName(), snapshot, false)), "alice", build.getSpec().createdAt()));
        objects.put("send-png", copy(outgoing));
        when(images.read(png)).thenReturn(Mono.just(rendered));
        gateway.unavailable = false;
        assertThat(worker.step("send-png").block()).isTrue();
        assertThat(gateway.sent).isEqualTo(1);
        assertThat(gateway.lastDelivery).hasFieldOrPropertyWithValue("fileName", "BG1TEST-BI1KBU-eQSL.png");
        verify(images).read(png);
        verify(templates).renderSnapshot(any(), any());
        assertThat(store.attempt("send-png", 1).block().getSpec().cardSnapshot()).isEqualTo(snapshot);
    }

    @Test void revokedOrRecreatedRunnerCannotSendFrozenCard() {
        task("permission", 1, true); revoked = true;
        assertThatThrownBy(() -> worker.step("permission").block()).isInstanceOf(ResponseStatusException.class);
        revoked = false; ((User) objects.get("alice")).getMetadata().setCreationTimestamp(NOW.plusSeconds(1));
        assertThatThrownBy(() -> worker.step("permission").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(gateway.sent).isZero(); assertThat(store.attempt("permission", 1).block()).isNull();
    }

    @Test void blockedInstanceContinuesExistingCardButCannotGenerateNewCard() {
        blocked = true; task("existing", 1, true); worker.step("existing").block();
        assertThat(store.item("existing", 1).block().getState()).isEqualTo(EqslSendItem.State.ACCEPTED);
        task("new", 1, false);
        assertThatThrownBy(() -> worker.step("new").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(store.attempt("new", 1).block()).isNull(); assertThat(gateway.sent).isEqualTo(1);
    }

    @Test void qsoChangedAfterConfirmationSkipsOnlyThatItem() {
        task("changed", 2, false);
        when(sources.verifyAndCommit(any(), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenReturn(Mono.error(new EqslQsoSource.SourceChanged("通联已更正")));
        assertThat(worker.step("changed").block()).isTrue();
        assertThat(worker.step("changed").block()).isTrue();
        assertThat(store.item("changed", 1).block().getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        assertThat(store.item("changed", 2).block().getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        assertThat(gateway.sent).isZero();
    }

    @Test void workerDoesNotProcessUnselectedPlansAfterContinuation() {
        var task = task("selected", 3, false);
        task.setSelectedItemNumbers(List.of(2));
        objects.put("selected", copy(task));
        when(sources.verifyAndCommit(any(), anyString(), any(EqslCard.QsoSnapshot.class), any(Supplier.class)))
            .thenReturn(Mono.error(new EqslQsoSource.SourceChanged("通联已更正")));
        assertThat(worker.step("selected").block()).isTrue();
        assertThat(worker.step("selected").block()).isFalse();
        assertThat(store.item("selected", 1).block()).isNull();
        assertThat(store.item("selected", 2).block()).isNotNull();
        assertThat(store.item("selected", 3).block()).isNull();
    }

    @Test void unknownAppearingAfterConfirmationStillRequiresRiskAcknowledgement() {
        task("risk", 1, true);
        when(cards.requireDuplicateRisk(any(EqslCard.class), eq(false))).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "须确认可能重复")));
        assertThatThrownBy(() -> worker.step("risk").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(gateway.sent).isZero(); assertThat(store.attempt("risk", 1).block()).isNull();
    }

    @Test void positivelyObservedExistingCardSkipsButOtherConflictsRemainErrors() {
        task("duplicate", 1, false);
        when(cards.requireNoCurrent("scope", "qso-1")).thenReturn(Mono.error(new EqslCardService.CurrentCardExists()));
        assertThat(worker.step("duplicate").block()).isTrue();
        assertThat(store.item("duplicate", 1).block().getState()).isEqualTo(EqslSendItem.State.SKIPPED);
        task("storage-conflict", 1, false);
        when(cards.requireNoCurrent("scope", "qso-1")).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "索引版本冲突")));
        assertThatThrownBy(() -> worker.step("storage-conflict").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(store.item("storage-conflict", 1).block()).isNull(); assertThat(gateway.sent).isZero();
    }

    @Test void auditFailureBeforeSendPreventsTransportAndRecoveryIsConservative() {
        task("audit", 1, true); auditFails = true;
        assertThatThrownBy(() -> worker.step("audit").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(gateway.sent).isZero();
        auditFails = false; worker.step("audit").block();
        // GENERATED audit was the failed boundary, so no send intent existed and sending is safe.
        assertThat(store.item("audit", 1).block().getState()).isEqualTo(EqslSendItem.State.ACCEPTED);
        assertThat(gateway.sent).isEqualTo(1);
    }

    @Test void sendIntentAuditFailureNeverSubmitsAndIsUnknownOnRecovery() {
        task("intent-audit", 1, true); auditFailAction = "SEND_BEGIN";
        assertThatThrownBy(() -> worker.step("intent-audit").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(gateway.sent).isZero();
        assertThat(store.attempt("intent-audit", 1).block().getState()).isEqualTo(EqslSendAttempt.State.SENDING);
        auditFailAction = null; worker.step("intent-audit").block();
        assertThat(store.item("intent-audit", 1).block().getState()).isEqualTo(EqslSendItem.State.UNKNOWN);
        assertThat(gateway.sent).isZero();
    }

    @Test void resultAuditFailureRetainsAcceptanceWithoutAnotherTransportCall() {
        task("accepted-audit", 1, true); auditFailAction = "SEND_RESULT";
        assertThatThrownBy(() -> worker.step("accepted-audit").block()).isInstanceOf(ResponseStatusException.class);
        assertThat(store.attempt("accepted-audit", 1).block().getState()).isEqualTo(EqslSendAttempt.State.ACCEPTED);
        auditFailAction = null; worker.step("accepted-audit").block();
        assertThat(store.item("accepted-audit", 1).block().getState()).isEqualTo(EqslSendItem.State.ACCEPTED);
        assertThat(gateway.sent).isEqualTo(1);
    }

    @Test void pauseDuringPreparationPreventsBeginningAnAttempt() {
        var task = task("paused", 1, true);
        gateway.onPrepare = () -> { task.setState(EqslSendTask.State.PAUSED); objects.put("paused", copy(task)); };
        assertThat(worker.step("paused").block()).isFalse();
        assertThat(gateway.sent).isZero(); assertThat(store.attempt("paused", 1).block()).isNull();
    }

    @Test void stopWaitsForAdmittedDeliveryResultAndNewStartHasNewSession() throws Exception {
        task("stopping", 1, true); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        gateway.onSend = () -> {
            entered.countDown();
            try { if (!release.await(5, TimeUnit.SECONDS)) { throw new IllegalStateException("test timeout"); } }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
        };
        String previous = worker.session(); worker.launch("stopping");
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        var stopped = CompletableFuture.runAsync(worker::stop);
        try { assertThat(stopped.isDone()).isFalse(); }
        finally { release.countDown(); }
        stopped.get(5, TimeUnit.SECONDS);
        assertThat(store.attempt("stopping", 1).block().getState()).isEqualTo(EqslSendAttempt.State.ACCEPTED);
        worker.start(); assertThat(worker.session()).isNotEqualTo(previous);
        assertThat(worker.step("stopping").block()).isFalse(); assertThat(gateway.sent).isEqualTo(1);
    }

    @Test void restoredRunningTaskDoesNotRunWithoutExplicitContinuation() {
        var task = task("restored", 1, true); EqslSendService.normalizeRestored(task); objects.put("restored", copy(task));
        assertThat(worker.step("restored").block()).isFalse(); assertThat(gateway.sent).isZero();
    }

    @Test void buildRecoversAnAlreadyGeneratedCardWithoutChangingItsTemplateDigest() {
        // This is the exact pre-vertical-alignment JSON shape used by snapshotDigest.
        String legacyTemplate = """
            {"templateId":"image-template","businessRevision":"image-revision","name":"中文卡图","layout":{"width":64,"height":64,"backgroundFit":"COVER","elements":[{"id":"call","content":"{{call}}","x":0,"y":0,"width":64,"height":64,"fontId":"noto-sans-sc","fontSize":20.0,"color":"#123456","bold":false,"italic":false,"alignment":"CENTER"}]},"image":{"attachmentName":"background","path":"/upload/background.png"}}
            """.strip();
        var frozenTemplate = JsonUtils.jsonToObject(legacyTemplate, EqslTemplate.Snapshot.class);
        var json = JsonMapper.builder().build();
        assertThat(json.writeValueAsString(frozenTemplate)).isEqualTo(legacyTemplate);

        var task = task("legacy-generated", 1, false);
        var plan = task.getSpec().plan().getFirst();
        String legacyDigest = RequestIdentity.digest(json.writeValueAsString(plan.qso()), legacyTemplate);
        task.setSpec(new EqslSendTask.Spec("scope", task.getSpec().requestDigest(), List.of(new EqslSendTask.Plan(
            plan.number(), plan.qso(), frozenTemplate, plan.mailTemplate(), plan.recipientAddress(), plan.subject(),
            plan.body(), plan.missingFields(), null, null, false)), "alice", NOW));
        objects.put("legacy-generated", copy(task));
        String cardId = EqslSendStore.cardId("legacy-generated", 1);
        var generated = card(cardId, plan.qso().qsoId());
        var original = generated.getCurrentSnapshot();
        generated.setCurrentSnapshot(new EqslCard.Snapshot(EqslSendStore.snapshotId("legacy-generated", 1),
            legacyDigest, plan.qso(), frozenTemplate, original.png(), "alice", NOW));
        cardObjects.put(cardId, (EqslCard) copy(generated));

        var restoredPlan = ((EqslSendTask) objects.get("legacy-generated")).getSpec().plan().getFirst();
        assertThat(EqslCardService.snapshotDigest(restoredPlan.qso(), restoredPlan.imageTemplate())).isEqualTo(legacyDigest);
        assertThat(worker.step("legacy-generated").block()).isTrue();
        assertThat(store.item("legacy-generated", 1).block().getState()).isEqualTo(EqslSendItem.State.GENERATED);
        assertThat(cardObjects.get(cardId).getCurrentSnapshot().requestDigest()).isEqualTo(legacyDigest);
        assertThat(cardObjects.get(cardId).getCurrentSnapshot().png()).isEqualTo(original.png());
        assertThat(store.attempt("legacy-generated", 1).block()).isNull();
        assertThat(gateway.sent).isZero();
    }
}
