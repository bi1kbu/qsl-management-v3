package com.bi1kbu.qsl.papermail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.parcel.Parcel;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.security.AccessControl;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.infra.utils.JsonUtils;

class PaperMailServiceTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final PaperMailGateway gateway = mock(PaperMailGateway.class);
    private final PaperMailGateway.Prepared prepared = mock(PaperMailGateway.Prepared.class);
    private final ExternalUrlSupplier urls = mock(ExternalUrlSupplier.class);
    private final Map<String, PaperMailNotice> notices = new LinkedHashMap<>();
    private final Map<String, PaperMailSettings> settings = new HashMap<>();
    private final Map<String, PaperMailSiteSettings> sites = new HashMap<>();
    private final Map<String, Card> cards = new HashMap<>();
    private final Map<String, ReceivedItem> received = new HashMap<>();
    private final Map<String, Parcel> parcels = new HashMap<>();
    private final AccessControl.Actor manager = new AccessControl.Actor("manager", true, true, true);
    private final AccessControl.Actor operator = new AccessControl.Actor("operator", false, false, true);
    private final String session = PaperMailEvent.currentSession();
    private PaperMailService service;
    private boolean allowed = true;
    private boolean blocked;
    private Predicate<PaperMailNotice> failNoticeWrite = value -> false;

    @BeforeEach void setup() throws Exception {
        when(urls.getRaw()).thenReturn(URI.create("https://radio.example/").toURL());
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(call.getArgument(0).equals("manager") ? manager : operator));
        when(access.requireSuperuser(any())).thenAnswer(call -> call.getArgument(0).equals(manager) ? Mono.just(manager) : denied());
        when(callsigns.requireOperation(any(), anyString(), eq(PermissionNode.P03))).thenAnswer(call ->
            allowed && !blocked ? Mono.just(instance(call.getArgument(1))) : denied());
        when(callsigns.requireManagement(any(), anyString(), eq(PermissionNode.P03))).thenAnswer(call ->
            allowed && !blocked && call.getArgument(0).equals(manager) ? Mono.just(instance(call.getArgument(1))) : denied());
        when(callsigns.requireCardContinuation(any(), anyString())).thenAnswer(call ->
            allowed ? Mono.just(instance(call.getArgument(1))) : denied());
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty());
        when(gateway.prepare()).thenReturn(Mono.just(prepared));
        when(prepared.send(any())).thenAnswer(call -> {
            PaperMailNotice notice = call.getArgument(0);
            assertThat(notices.get(notice.getMetadata().getName()).getState()).isEqualTo(PaperMailNotice.State.STARTED);
            assertThat(notices.get(notice.getMetadata().getName()).getPendingAudit()).isNull();
            return Mono.just(accepted());
        });
        storage(PaperMailNotice.class, notices);
        storage(PaperMailSettings.class, settings);
        storage(PaperMailSiteSettings.class, sites);
        when(client.fetch(eq(Card.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> cards.get(call.getArgument(1))));
        when(client.fetch(eq(ReceivedItem.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> received.get(call.getArgument(1))));
        when(client.fetch(eq(Parcel.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> parcels.get(call.getArgument(1))));
        service = service(session);
    }

    @Test void defaultsAreManualAndDisabledWithoutCreatingAnyStorage() {
        assertThat(service.getSettings(operator, "scope-a").block(TIMEOUT))
            .isEqualTo(new PaperMailModels.SettingsView(0L, PaperMailSettings.Policy.MANUAL, PaperMailSettings.Policy.MANUAL,
                PaperMailSettings.Policy.MANUAL, false));
        assertThat(service.getSiteSettings(manager).block(TIMEOUT)).isEqualTo(new PaperMailModels.SiteView(0L, false, false));
        assertThat(settings).isEmpty(); assertThat(sites).isEmpty(); assertThat(notices).isEmpty();
        fails(403, () -> service.saveSettings(operator, "scope-a", policies(0L, PaperMailSettings.Policy.AUTO_SEND)).block(TIMEOUT));
        fails(403, () -> service.getSiteSettings(operator).block(TIMEOUT));
    }

    @Test void capturedBusinessEventReplaysAreIdempotentAndManualSendIsOnceOnly() {
        var event = produced("card-a", "scope-a");
        service.recordEvent(operator, event).block(TIMEOUT);
        service.recordEvent(operator, event).block(TIMEOUT);
        assertThat(notices).hasSize(1);
        var view = service.get(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT);
        assertThat(view.state()).isEqualTo(PaperMailNotice.State.WAITING);
        assertThat(view.canSend()).isTrue();
        var sent = service.send(operator, "scope-a", view.id(), new PaperMailModels.Change(view.version())).block(TIMEOUT);
        assertThat(sent.state()).isEqualTo(PaperMailNotice.State.SUBMITTED_TO_SMTP);
        assertThat(sent.canSend()).isFalse();
        service.send(operator, "scope-a", view.id(), new PaperMailModels.Change(view.version())).block(TIMEOUT);
        service.recordEvent(operator, event).block(TIMEOUT);
        verify(prepared, times(1)).send(any());
    }

    @Test void policySnapshotAndConfirmedEmailDoNotChangeWithLaterSettings() {
        var event = produced("card-a", "scope-a");
        service.recordEvent(operator, event).block(TIMEOUT);
        service.saveSettings(manager, "scope-a", policies(0L, PaperMailSettings.Policy.AUTO_SKIP)).block(TIMEOUT);
        var view = service.get(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT);
        assertThat(view.policy()).isEqualTo(PaperMailSettings.Policy.MANUAL);
        assertThat(view.email()).isEqualTo("recipient@example.test");
        assertThat(view.state()).isEqualTo(PaperMailNotice.State.WAITING);
        verify(prepared, never()).send(any());
    }

    @Test void automaticPolicyRequiresTeamGateAndDoesNotRetroactivelySend() {
        service.saveSettings(manager, "scope-a", policies(0L, PaperMailSettings.Policy.AUTO_SEND)).block(TIMEOUT);
        var first = produced("card-a", "scope-a");
        service.recordEvent(operator, first).block(TIMEOUT);
        assertThat(notice(first).getState()).isEqualTo(PaperMailNotice.State.WAITING);
        service.saveSiteSettings(manager, new PaperMailModels.SiteInput(0L, true)).block(TIMEOUT);
        service.recordEvent(operator, first).block(TIMEOUT);
        verify(prepared, never()).send(any());
        var second = produced("card-b", "scope-a");
        service.recordEvent(operator, second).block(TIMEOUT);
        assertThat(notice(second).getState()).isEqualTo(PaperMailNotice.State.SUBMITTED_TO_SMTP);
        verify(prepared, times(1)).send(any());
    }

    @ParameterizedTest @ValueSource(strings = {"old-process", "restored:backup-job"})
    void previousProcessOrRestoredEventWithoutNoticeIsSkippedRatherThanBackfilled(String origin) {
        service.saveSettings(manager, "scope-a", policies(0L, PaperMailSettings.Policy.AUTO_SEND)).block(TIMEOUT);
        service.saveSiteSettings(manager, new PaperMailModels.SiteInput(0L, true)).block(TIMEOUT);
        var current = produced("card-a", "scope-a");
        var old = new PaperMailEvent(current.eventId(), current.callsignId(), current.scene(), current.sourceId(),
            current.senderCallsign(), current.recipientCallsign(), current.cardIds(), current.email(), current.occurredAt(),
            null, null, null, origin);
        service.recordEvent(operator, old).block(TIMEOUT);
        assertThat(notice(old).getState()).isEqualTo(PaperMailNotice.State.SKIPPED);
        assertThat(notice(old).getFailure()).isEqualTo("INTERRUPTED_BEFORE_NOTICE");
        verify(prepared, never()).send(any());
    }

    @Test void failedStartAuditIsRecoverableWithoutEverBeginningTransport() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        when(audit.append(any())).thenAnswer(call -> {
            AuditEvent captured = call.getArgument(0);
            return captured.action().equals("START_SEND") ? Mono.error(new IllegalStateException("audit unavailable")) : Mono.empty();
        });
        assertThatThrownBy(() -> send(event)).isInstanceOf(IllegalStateException.class);
        assertThat(notice(event).getState()).isEqualTo(PaperMailNotice.State.STARTED);
        assertThat(notice(event).getPendingAudit()).isNotNull();
        doReturn(Mono.empty()).when(audit).append(any());
        assertThat(service.retryAudit(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT).state())
            .isEqualTo(PaperMailNotice.State.UNKNOWN);
        assertThat(send(event).state()).isEqualTo(PaperMailNotice.State.UNKNOWN);
        verify(prepared, never()).send(any());
    }

    @Test void queuedSendAndDisconnectedRequestDoNotCreateAnotherAttempt() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        var submitted = reactor.core.publisher.Sinks.<EqslSmtpSender.Result>one();
        doReturn(submitted.asMono()).when(prepared).send(any());
        var first = service.send(operator, "scope-a", PaperMailService.idFor(event),
            new PaperMailModels.Change(notice(event).getMetadata().getVersion())).subscribe();
        first.dispose();
        var second = service.send(operator, "scope-a", PaperMailService.idFor(event),
            new PaperMailModels.Change(notice(event).getMetadata().getVersion())).toFuture();
        assertThat(second).isNotDone();
        submitted.tryEmitValue(accepted());
        assertThat(second.join().state()).isEqualTo(PaperMailNotice.State.SUBMITTED_TO_SMTP);
        verify(prepared, times(1)).send(any());
    }

    @Test void failedConfigurationIsTerminalAndNeverStartsTransport() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        when(gateway.prepare()).thenReturn(Mono.error(new IllegalStateException("secret must not escape")));
        var result = send(event);
        assertThat(result.state()).isEqualTo(PaperMailNotice.State.FAILED);
        assertThat(result.failure()).doesNotContain("secret");
        assertThat(result.startedAt()).isNull();
        when(gateway.prepare()).thenReturn(Mono.just(prepared));
        send(event);
        verify(prepared, never()).send(any());
    }

    @Test void smtpRejectionIsTerminalAndNeverSentAgain() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        doReturn(Mono.just(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.FAILED,
            EqslSmtpSender.Reason.SMTP_REJECTED, 550, null, false))).when(prepared).send(any());
        assertThat(send(event).state()).isEqualTo(PaperMailNotice.State.FAILED);
        send(event); verify(prepared, times(1)).send(any());
    }

    @Test void unknownSubmissionNeverRetriesEvenThroughBatchOrEventReplay() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        doReturn(Mono.just(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.UNKNOWN,
            EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN, null, null, false))).when(prepared).send(any());
        assertThat(send(event).state()).isEqualTo(PaperMailNotice.State.UNKNOWN);
        service.batchSend(operator, "scope-a", new PaperMailModels.BatchInput(List.of(PaperMailService.idFor(event), PaperMailService.idFor(event)))).block(TIMEOUT);
        service.recordEvent(operator, event).block(TIMEOUT);
        verify(prepared, times(1)).send(any());
    }

    @Test void unexpectedTransportAdapterFailureIsUnknownAndDoesNotLeakSensitiveDetails() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        doReturn(Mono.error(new IllegalStateException("SYNTHETIC_SECRET recipient@example.test"))).when(prepared).send(any());
        var result = send(event);
        assertThat(result.state()).isEqualTo(PaperMailNotice.State.UNKNOWN);
        assertThat(result.failure()).doesNotContain("SYNTHETIC_SECRET", "recipient@example.test");
        send(event); verify(prepared, times(1)).send(any());
    }

    @Test void resultWriteFailureLeavesStartedAndRestartProjectsUnknownWithoutResubmitting() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        failNoticeWrite = value -> value.getState() == PaperMailNotice.State.SUBMITTED_TO_SMTP;
        fails(503, () -> send(event));
        assertThat(notice(event).getState()).isEqualTo(PaperMailNotice.State.STARTED);
        failNoticeWrite = value -> false;
        service = service("new-process");
        assertThat(service.get(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT).state())
            .isEqualTo(PaperMailNotice.State.UNKNOWN);
        assertThat(send(event).state()).isEqualTo(PaperMailNotice.State.UNKNOWN);
        verify(prepared, times(1)).send(any());
    }

    @Test void skipIsTerminalAndVersionConflictDoesNotSend() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        fails(409, () -> service.send(operator, "scope-a", PaperMailService.idFor(event), new PaperMailModels.Change(0L)).block(TIMEOUT));
        var notice = notice(event);
        assertThat(service.skip(operator, "scope-a", notice.getMetadata().getName(), new PaperMailModels.Change(notice.getMetadata().getVersion()))
            .block(TIMEOUT).state()).isEqualTo(PaperMailNotice.State.SKIPPED);
        send(event); verify(prepared, never()).send(any());
    }

    @Test void currentPermissionsAndSourceEligibilityAreCheckedBeforeSending() {
        var event = produced("card-a", "scope-a"); service.recordEvent(operator, event).block(TIMEOUT);
        fails(404, () -> service.get(operator, "scope-b", PaperMailService.idFor(event)).block(TIMEOUT));
        allowed = false;
        fails(403, () -> send(event)); allowed = true;
        cards.get("card-a").setSpec(cards.get("card-a").getSpec().deletedBy("manager", NOW));
        fails(409, () -> send(event));
        assertThat(notice(event).getState()).isEqualTo(PaperMailNotice.State.WAITING);
        verify(prepared, never()).send(any());
    }

    @Test void blockedInstanceAllowsSpecificCardContinuationButNotGlobalOrNewBusinessMailWork() {
        var event = produced("card-a", "scope-a"); blocked = true;
        service.recordEvent(operator, event).block(TIMEOUT);
        assertThat(service.get(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT).state())
            .isEqualTo(PaperMailNotice.State.WAITING);
        when(client.listBy(eq(PaperMailNotice.class), any(), any())).thenAnswer(call -> Mono.just(
            new run.halo.app.extension.ListResult<>(1, 20, notices.size(), List.copyOf(notices.values()))));
        assertThat(service.list(operator, "scope-a", 1, 20, "card-a").block(TIMEOUT).items()).hasSize(1);
        service.recover(operator, "scope-a", new PaperMailModels.RecoverInput("card-a")).block(TIMEOUT);
        assertThat(send(event).state()).isEqualTo(PaperMailNotice.State.SUBMITTED_TO_SMTP);
        service.retryAudit(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT);
        fails(403, () -> service.list(operator, "scope-a", 1, 20, null).block(TIMEOUT));
        fails(403, () -> service.getSettings(operator, "scope-a").block(TIMEOUT));
        fails(403, () -> service.saveSettings(manager, "scope-a", policies(0L, PaperMailSettings.Policy.AUTO_SEND)).block(TIMEOUT));
        fails(403, () -> service.preview(operator, "scope-a", PaperMailEvent.Scene.PRODUCED).block(TIMEOUT));
        fails(403, () -> service.test(operator, "scope-a", new PaperMailModels.TestInput(UUID.randomUUID().toString(),
            PaperMailEvent.Scene.PRODUCED, "test@example.test")).block(TIMEOUT));
        var incoming = new PaperMailEvent("received", "scope-a", PaperMailEvent.Scene.RECEIVED, "received-a", "BI1KBU", "JA1ABC",
            List.of(), "confirmed@example.test", NOW, "2026-12-01", "R-000001", null, session);
        fails(503, () -> service.recordEvent(operator, incoming).block(TIMEOUT));
        fails(404, () -> service.list(operator, "scope-b", 1, 20, "card-a").block(TIMEOUT));
        allowed = false;
        fails(403, () -> service.get(operator, "scope-a", PaperMailService.idFor(event)).block(TIMEOUT));
        fails(403, () -> service.list(operator, "scope-a", 1, 20, "card-a").block(TIMEOUT));
        verify(prepared, times(1)).send(any());
    }

    @Test void receivedNoticeUsesIndependentPhysicalDateAndDoesNotNeedLinkedOutgoingCard() {
        String sourceId = "received-0535ecab-08e1-4b4d-a253-0e7ba1df527e";
        var event = new PaperMailEvent("received-event", "scope-a", PaperMailEvent.Scene.RECEIVED, sourceId,
            "BI1KBU", "JA1ABC", List.of(), "recipient@example.test", NOW, "2026-12-01", "R-000001", null, session);
        var item = new ReceivedItem(); item.setMetadata(RequestIdentity.metadata(sourceId));
        item.setSpec(new ReceivedItem.Spec("scope-a", 1L, new ReceivedFields(ReceivedItem.Kind.QSL, "JA1ABC", "2026-12-01", null, "private note"),
            "operator", NOW, "operator", NOW)); item.setPaperMailEvent(event); received.put(sourceId, item);
        service.recordEvent(operator, event).block(TIMEOUT);
        var result = send(event);
        assertThat(result.body()).contains("2026-12-01", "感谢交换", "收到实物编号：R-000001")
            .doesNotContain("private note", sourceId, "卡片编号：");
        assertThat(result.state()).isEqualTo(PaperMailNotice.State.SUBMITTED_TO_SMTP);
    }

    @Test void oneDispatchGroupWithSeveralCardsCreatesExactlyOneMessageAndSnapshotLink() {
        blocked = true;
        var group = new Parcel.ConfirmationGroup("group-a", "scope-a", "BI1KBU", "JA1ABC", List.of("card-a", "card-b"), "token", null);
        var event = new PaperMailEvent("dispatch-a", "scope-a", PaperMailEvent.Scene.DISPATCHED, "parcel-a", "BI1KBU", "JA1ABC",
            group.cardIds(), "recipient@example.test", NOW, null, null, "/receipt#parcel-a/group-a/token", session);
        var parcel = new Parcel(); parcel.setMetadata(RequestIdentity.metadata("parcel-a"));
        parcel.setSpec(new Parcel.Spec(new Parcel.Contact("name", null, "address", null, null, null, "other@example.test"), "digest", List.of(group),
            new Parcel.Dispatch("post", null, "operator", NOW), "operator", NOW, "operator", NOW));
        parcel.setPaperMailEvents(List.of(event)); parcels.put("parcel-a", parcel);
        service.recordEvent(operator, event).block(TIMEOUT); service.recordEvent(operator, event).block(TIMEOUT);
        var result = send(event);
        assertThat(result.body()).contains("card-a", "card-b", "https://radio.example/receipt#parcel-a/group-a/token")
            .doesNotContain("address", "other@example.test");
        assertThat(notices).hasSize(1); verify(prepared, times(1)).send(any());
    }

    @Test void testRequestReplaysDoNotSendAgainOrModifyBusinessSources() {
        var input = new PaperMailModels.TestInput(UUID.randomUUID().toString(), PaperMailEvent.Scene.DISPATCHED, "test@example.test");
        var first = service.test(operator, "scope-a", input).block(TIMEOUT);
        var second = service.test(operator, "scope-a", input).block(TIMEOUT);
        assertThat(second.id()).isEqualTo(first.id()); assertThat(first.test()).isTrue();
        assertThat(first.body()).contains("测试").doesNotContain("/receipt#");
        assertThat(cards).isEmpty(); assertThat(received).isEmpty(); assertThat(parcels).isEmpty();
        verify(prepared, times(1)).send(any());
    }

    @Test void receivedPreviewAndTestUseExplicitSampleReceiptNumberWithoutAnOutgoingCard() {
        var preview = service.preview(operator, "scope-a", PaperMailEvent.Scene.RECEIVED).block(TIMEOUT);
        assertThat(preview.body()).contains("收到实物编号：R-TEST").doesNotContain("C-TEST", "卡片编号：");
        assertThat(notices).isEmpty(); verify(prepared, never()).send(any());
        var result = service.test(operator, "scope-a", new PaperMailModels.TestInput(UUID.randomUUID().toString(),
            PaperMailEvent.Scene.RECEIVED, "test@example.test")).block(TIMEOUT);
        assertThat(result.body()).contains("收到实物编号：R-TEST").doesNotContain("C-TEST", "卡片编号：");
        assertThat(result.cardIds()).isEmpty();
    }

    @Test void recoveryOnlyUsesAnExistingCapturedSourceEvent() {
        var event = produced("card-a", "scope-a");
        service.recover(operator, "scope-a", new PaperMailModels.RecoverInput("card-a")).block(TIMEOUT);
        assertThat(notices).hasSize(1);
        service.recover(operator, "scope-a", new PaperMailModels.RecoverInput("card-a")).block(TIMEOUT);
        assertThat(notices).hasSize(1); verify(prepared, never()).send(any());
        cards.get("card-a").setPaperMailEvent(null); notices.clear();
        service.recover(operator, "scope-a", new PaperMailModels.RecoverInput("card-a")).block(TIMEOUT);
        assertThat(notices).isEmpty();
    }

    private PaperMailService service(String origin) {
        var operations = new PaperMailOperations(new QslMaintenance()); operations.indexesReady();
        return new PaperMailService(client, callsigns, access, operations, audit, gateway, urls, origin);
    }
    private static EqslSmtpSender.Result accepted() {
        return new EqslSmtpSender.Result(EqslSmtpSender.Outcome.ACCEPTED, EqslSmtpSender.Reason.SERVER_ACCEPTED,
            null, NOW, false);
    }
    private PaperMailModels.View send(PaperMailEvent event) {
        var notice = notice(event);
        return service.send(operator, event.callsignId(), notice.getMetadata().getName(), new PaperMailModels.Change(notice.getMetadata().getVersion())).block(TIMEOUT);
    }
    private PaperMailNotice notice(PaperMailEvent event) { return notices.get(PaperMailService.idFor(event)); }
    private PaperMailEvent produced(String id, String scope) {
        var event = new PaperMailEvent("produce:" + id, scope, PaperMailEvent.Scene.PRODUCED, id, "BI1KBU", "JA1ABC",
            List.of(id), "recipient@example.test", NOW, null, null, null, session);
        var card = new Card(); card.setMetadata(RequestIdentity.metadata(id));
        card.setSpec(new Card.Spec(scope, "design", "name", List.of(), Card.Stage.MADE, false, false, null, null,
            "operator", NOW, "operator", NOW));
        card.setProduction(new Card.Production(Card.ProductionMethod.HANDWRITTEN, "operator", NOW));
        card.setPaperMailEvent(event); cards.put(id, card); return event;
    }
    private static PaperMailModels.SettingsInput policies(Long version, PaperMailSettings.Policy policy) {
        return new PaperMailModels.SettingsInput(version, policy, policy, policy);
    }
    private static CallsignInstance instance(String scope) {
        var value = new CallsignInstance(); value.setMetadata(RequestIdentity.metadata(scope));
        value.setSpec(new CallsignInstance.Spec("BI1KBU", "owner", "activity", true, false, "manager", NOW, "manager", NOW, NOW, 0)); return value;
    }
    private <T extends AbstractExtension> void storage(Class<T> type, Map<String, T> store) {
        when(client.fetch(eq(type), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(store.get(call.getArgument(1)), type)));
        when(client.create(any(type))).thenAnswer(call -> Mono.fromSupplier(() -> {
            T candidate = call.getArgument(0);
            if (candidate instanceof PaperMailNotice notice && failNoticeWrite.test(notice)) { throw new IllegalStateException("unconfirmed write"); }
            candidate.getMetadata().setVersion(1L); store.put(candidate.getMetadata().getName(), copy(candidate, type)); return candidate;
        }));
        when(client.update(any(type))).thenAnswer(call -> Mono.fromSupplier(() -> {
            T candidate = call.getArgument(0); T existing = store.get(candidate.getMetadata().getName());
            if (candidate instanceof PaperMailNotice notice && failNoticeWrite.test(notice)) { throw new IllegalStateException("unconfirmed write"); }
            if (!candidate.getMetadata().getVersion().equals(existing.getMetadata().getVersion())) { throw new OptimisticLockingFailureException("stale"); }
            candidate.getMetadata().setVersion(candidate.getMetadata().getVersion() + 1);
            store.put(candidate.getMetadata().getName(), copy(candidate, type)); return candidate;
        }));
    }
    private static <T> T copy(T value, Class<T> type) { return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), type); }
    private static <T> Mono<T> denied() { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "denied")); }
    private static void fails(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
