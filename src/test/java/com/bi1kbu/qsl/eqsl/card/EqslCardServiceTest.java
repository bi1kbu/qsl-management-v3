package com.bi1kbu.qsl.eqsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardQuery;
import com.bi1kbu.qsl.card.CardRecordsQuery;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.BackgroundFit;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.eqsl.send.EqslSendHistory;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateModels;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.reference.SharedProfileService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class EqslCardServiceTest {
    private static final String SCOPE = "instance-a";
    private final Actor alice = new Actor("alice", false, false, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final EqslSendHistory history = mock(EqslSendHistory.class);
    private final EqslImages pngs = mock(EqslImages.class);
    private final CardImageService images = mock(CardImageService.class);
    private final EqslTemplateService templates = mock(EqslTemplateService.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final EqslOperations operations = new EqslOperations(maintenance);
    private final QsoOperations qsoOperations = new QsoOperations(maintenance);
    private final EqslQsoSource sources = new EqslQsoSource(client, callsigns, qsoOperations);
    private final SharedProfileService profiles = mock(SharedProfileService.class);
    private final EqslCardService service = new EqslCardService(client, callsigns, operations, audit,
        history, pngs, images, templates, sources, profiles);
    private final Map<String, EqslCard> stored = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private final List<EqslSendAttempt> attempts = new ArrayList<>();
    private final EqslTemplate.Snapshot template = new EqslTemplate.Snapshot("template-a", "template-revision", "卡图",
        new EqslTemplateModels.Layout(800L, 600L, BackgroundFit.COVER, List.of()), new CardImage("background", "/upload/background.png"));
    private final EqslCard.Png png = new EqslCard.Png(new CardImage("generated", "/upload/generated.png"), "a".repeat(64), 100);
    private Qso qso;
    private boolean revoked;
    private boolean p03 = true;
    private Runnable afterRender = () -> { };

    @BeforeEach
    void setUp() {
        when(profiles.contact(any(Actor.class), anyString())).thenReturn(Mono.empty());
        operations.indexesReady(); qsoOperations.indexesReady();
        qso = qso();
        var instance = new CallsignInstance(); instance.setMetadata(RequestIdentity.metadata(SCOPE));
        when(callsigns.requireAccessible(alice, SCOPE)).thenAnswer(call -> access(instance));
        when(callsigns.requireCardAccessible(eq(alice), anyString())).thenAnswer(call -> access(instance));
        when(callsigns.requireOperation(alice, SCOPE, PermissionNode.P03))
            .thenAnswer(call -> p03 ? access(instance) : denied());
        when(callsigns.requireCardContinuation(alice, SCOPE)).thenAnswer(call -> access(instance));
        when(callsigns.requireCardManagement(alice, SCOPE)).thenAnswer(call -> access(instance));
        when(callsigns.requireCardAuditRecovery(alice, SCOPE)).thenAnswer(call -> access(instance));
        when(callsigns.cardPermissions(alice, instance)).thenAnswer(call -> Mono.just(new ApiModels.InstancePermissions(
            false, false, false, false, p03, true, false, true, true, false, false, false, true, true, true)));
        when(client.fetch(eq(EqslCard.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> copy(stored.get(call.getArgument(1)))));
        when(client.fetch(Qso.class, "qso-a")).thenAnswer(call -> Mono.fromSupplier(() -> JsonUtils.jsonToObject(JsonUtils.objectToJson(qso), Qso.class)));
        when(client.listAll(eq(EqslCard.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(stored.values().stream().map(EqslCardServiceTest::copy).toList())));
        when(client.create(any(EqslCard.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            EqslCard value = call.getArgument(0); value.getMetadata().setVersion(1L);
            stored.put(value.getMetadata().getName(), copy(value)); return value;
        }));
        when(client.update(any(EqslCard.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            EqslCard value = call.getArgument(0);
            var previous = stored.get(value.getMetadata().getName());
            if (!value.getMetadata().getVersion().equals(previous.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale version");
            }
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            stored.put(value.getMetadata().getName(), copy(value)); return value;
        }));
        successfulAudit();
        when(history.forCard(anyString(), anyString())).thenAnswer(call -> Flux.defer(() -> Flux.fromIterable(attempts)));
        when(images.view(any(CardImage.class))).thenAnswer(call -> {
            CardImage value = call.getArgument(0);
            return Mono.just(new CardImageService.ImageView(value.attachmentName(), value.path(), value.path(), null));
        });
        when(templates.snapshot(alice, SCOPE, "template-a")).thenReturn(Mono.just(template));
        when(templates.renderSnapshot(eq(template), any(ApiModels.QsoView.class)))
            .thenAnswer(call -> Mono.fromSupplier(() -> { afterRender.run(); return new byte[] {1, 2, 3}; }));
        when(pngs.save(eq(alice), anyString(), any(EqslCard.QsoSnapshot.class), any(byte[].class))).thenReturn(Mono.just(png));
    }

    @Test
    void createReplayDoesNotCreateDuplicateAndOnlyVoidingReleasesQsoAssociation() {
        var original = snapshot("original", "digest");
        var created = service.commitNew(alice, SCOPE, "card-a", original).block();
        assertThat(service.commitNew(alice, SCOPE, "card-a", original).block().getMetadata().getVersion()).isEqualTo(created.getMetadata().getVersion());
        assertThat(events).hasSize(1);
        fails(409, () -> service.commitNew(alice, SCOPE, "card-a", snapshot("different", "changed")).block());
        fails(409, () -> service.commitNew(alice, SCOPE, "card-b", original).block());
        var voided = service.voidCard(alice, SCOPE, "card-a", new EqslCardModels.Void(created.getMetadata().getVersion(),
            created.getBusinessRevision(), "撤销错误卡片")).block();
        assertThat(voided.voided()).isTrue();
        assertThat(stored.get("card-a").getCurrentSnapshot()).isEqualTo(original);
        assertThat(stored.get("card-a").activeQsoKey()).isNull();
        fails(409, () -> service.forSend(alice, SCOPE, "card-a").block());
        assertThat(service.commitNew(alice, SCOPE, "card-b", original).block().activeQsoKey()).isEqualTo(SCOPE + ":qso-a");
        assertThat(stored).hasSize(2);
    }

    @Test
    void rebuildRetainsOldSnapshotAndReplayNeverAdoptsLaterQsoChanges() {
        var original = createCard(); var command = rebuild(original);
        var rebuilt = service.rebuild(alice, SCOPE, "card-a", command).block();
        assertThat(rebuilt.currentSnapshot().snapshotId()).isNotEqualTo(original.getCurrentSnapshot().snapshotId());
        assertThat(stored.get("card-a").getRetainedSnapshots()).containsExactly(original.getCurrentSnapshot());
        assertThat(stored.get("card-a").getCurrentSnapshot().qso().businessRevision()).isEqualTo("qso-revision");
        qso.setBusinessRevision("later-qso-revision");
        assertThat(service.rebuild(alice, SCOPE, "card-a", command).block()).isEqualTo(rebuilt);
        verify(templates, times(1)).renderSnapshot(eq(template), any(ApiModels.QsoView.class));
        verify(pngs, times(1)).save(eq(alice), anyString(), any(EqslCard.QsoSnapshot.class), any(byte[].class));
        assertThat(events).hasSize(2);
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", new EqslCardModels.Rebuild(command.requestId(),
            command.version(), command.businessRevision(), "another-template")).block());
    }

    @ParameterizedTest
    @EnumSource(value = EqslSendAttempt.State.class, names = {"ACCEPTED", "UNKNOWN"})
    void acceptedOrUnknownProtectsImageButAllowsExplicitOriginalCardResend(EqslSendAttempt.State state) {
        var card = createCard(); attempts.add(attempt(card, state));
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block());
        assertThat(service.forSend(alice, SCOPE, "card-a").block().getCurrentSnapshot()).isEqualTo(card.getCurrentSnapshot());
        var view = service.get(alice, SCOPE, "card-a").block();
        assertThat(view.canRebuild()).isFalse(); assertThat(view.canSend()).isTrue(); assertThat(view.canVoid()).isTrue();
        verify(templates, never()).renderSnapshot(any(), any());
        verify(pngs, never()).save(any(), any(), any(), any());
        assertThat(stored.get("card-a").getCurrentSnapshot()).isEqualTo(card.getCurrentSnapshot());
    }

    @Test
    void inFlightAndPendingAttemptAuditBlockRebuildResendAndVoid() {
        var card = createCard(); var attempt = attempt(card, EqslSendAttempt.State.SENDING); attempts.add(attempt);
        fails(409, () -> service.forSend(alice, SCOPE, "card-a").block());
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block());
        fails(409, () -> service.voidCard(alice, SCOPE, "card-a", new EqslCardModels.Void(card.getMetadata().getVersion(), card.getBusinessRevision(), "撤销")).block());
        var view = service.get(alice, SCOPE, "card-a").block();
        assertThat(view.canSend()).isFalse(); assertThat(view.canVoid()).isFalse();
        attempt.setState(EqslSendAttempt.State.FAILED);
        attempt.setPendingAudit(new AuditEvent("pending", Instant.EPOCH, "alice", SCOPE, "EqslSendAttempt", "attempt", "RESULT", List.of()));
        fails(409, () -> service.forSend(alice, SCOPE, "card-a").block());
        assertThat(service.get(alice, SCOPE, "card-a").block().auditPending()).isTrue();
        attempt.setPendingAudit(null);
        assertThat(service.forSend(alice, SCOPE, "card-a").block()).isNotNull();
    }

    @Test
    void duplicateRiskMustBeConfirmedAgainstHistoryAtSendingTime() {
        var card = createCard();
        service.requireDuplicateRisk(card, false).block();
        attempts.add(attempt(card, EqslSendAttempt.State.ACCEPTED));
        service.requireDuplicateRisk(card, false).block();
        // Another task can become UNKNOWN after this task's draft was created.
        attempts.add(attempt(card, EqslSendAttempt.State.UNKNOWN));
        fails(409, () -> service.requireDuplicateRisk(card, false).block());
        service.requireDuplicateRisk(card, true).block();
        assertThat(stored.get("card-a").getCurrentSnapshot()).isEqualTo(card.getCurrentSnapshot());
    }

    @Test
    void correctionRechecksCurrentPermissionAfterRenderingBeforePersistingSnapshot() {
        var card = createCard(); afterRender = () -> p03 = false;
        fails(403, () -> service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block());
        assertThat(stored.get("card-a").getCurrentSnapshot()).isEqualTo(card.getCurrentSnapshot());
        assertThat(stored.get("card-a").getRetainedSnapshots()).isEmpty();
        assertThat(events).hasSize(1);
        verify(pngs).save(eq(alice), anyString(), any(EqslCard.QsoSnapshot.class), any(byte[].class));
    }

    @Test
    void explicitlyFailedAttemptKeepsItsOriginalSnapshotWhenCardIsRebuilt() {
        var card = createCard(); var failed = attempt(card, EqslSendAttempt.State.FAILED); attempts.add(failed);
        var rebuilt = service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block();
        assertThat(rebuilt.canRebuild()).isTrue();
        assertThat(stored.get("card-a").getRetainedSnapshots()).containsExactly(card.getCurrentSnapshot());
        assertThat(failed.getSpec().cardSnapshot()).isEqualTo(card.getCurrentSnapshot());
        assertThat(failed.getSpec().cardSnapshot().snapshotId()).isNotEqualTo(rebuilt.currentSnapshot().snapshotId());
    }

    @Test
    void missingAndStaleVersionsFailBeforeRendering() {
        var card = createCard(); var command = rebuild(card);
        fails(400, () -> service.rebuild(alice, SCOPE, "card-a", new EqslCardModels.Rebuild(command.requestId(),
            null, card.getBusinessRevision(), "template-a")).block());
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", new EqslCardModels.Rebuild(command.requestId(),
            card.getMetadata().getVersion() - 1, card.getBusinessRevision(), "template-a")).block());
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", new EqslCardModels.Rebuild(command.requestId(),
            card.getMetadata().getVersion(), "stale-revision", "template-a")).block());
        verify(templates, never()).renderSnapshot(any(), any());
    }

    @Test
    void changedOrDeletedQsoDuringRenderingCannotBeCommitted() {
        var card = createCard(); afterRender = () -> qso.setBusinessRevision("changed-while-rendering");
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block());
        assertThat(stored.get("card-a").getCurrentSnapshot()).isEqualTo(card.getCurrentSnapshot());
        qso.setBusinessRevision("qso-revision"); afterRender = () -> qso.setDeleted(true);
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block());
        assertThat(stored.get("card-a").getRetainedSnapshots()).isEmpty();
    }

    @Test
    void concurrentCardChangeAfterRenderingCannotOverwriteNewerCard() {
        var card = createCard(); afterRender = () -> {
            var current = stored.get("card-a"); current.setBusinessRevision("concurrent-change");
            current.getMetadata().setVersion(current.getMetadata().getVersion() + 1);
        };
        fails(409, () -> service.rebuild(alice, SCOPE, "card-a", rebuild(card)).block());
        assertThat(stored.get("card-a").getBusinessRevision()).isEqualTo("concurrent-change");
        assertThat(stored.get("card-a").getCurrentSnapshot()).isEqualTo(card.getCurrentSnapshot());
    }

    @Test
    void auditFailureLeavesSingleOriginalCardAndRetryAppendsItsOriginalEvent() {
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        var snapshot = snapshot("original", "digest");
        fails(503, () -> service.commitNew(alice, SCOPE, "card-a", snapshot).block());
        String eventId = stored.get("card-a").getPendingAudit().id();
        fails(409, () -> service.forSend(alice, SCOPE, "card-a").block());
        successfulAudit();
        assertThat(service.retryAudit(alice, SCOPE, "card-a").block().auditPending()).isFalse();
        assertThat(service.commitNew(alice, SCOPE, "card-a", snapshot).block().getCurrentSnapshot()).isEqualTo(snapshot);
        assertThat(stored).hasSize(1); assertThat(events.keySet()).containsExactly(eventId);
        verify(client, times(1)).create(any(EqslCard.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"READ", "OPERATE", "MANAGE"})
    void cardResponseIncludesMailContentOnlyForCurrentOperationOrManagementPermission(String level) {
        var card = createCard();
        attempts.add(attempt(card, EqslSendAttempt.State.ACCEPTED));
        boolean operate = !level.equals("READ");
        boolean manage = level.equals("MANAGE");
        var permissions = new ApiModels.InstancePermissions(false, false, false, false,
            operate, manage, false, false, false, false, false, false, false, operate, manage);
        when(callsigns.cardPermissions(eq(alice), any(CallsignInstance.class))).thenReturn(Mono.just(permissions));
        when(profiles.contact(alice, "BB2BB"))
            .thenReturn(Mono.just(new SharedProfileService.Contact("profile-b", "profile@example.test")));

        var view = service.get(alice, SCOPE, "card-a").block();
        assertThat(view.currentSnapshot().image().url()).isEqualTo("/upload/generated.png");
        assertThat(view.qso().call()).isEqualTo("BB2BB");
        assertThat(view.canSend()).isEqualTo(operate);
        assertThat(view.canVoid()).isEqualTo(manage);
        if (operate) {
            assertThat(view.suggestedRecipientAddress()).isEqualTo("profile@example.test");
            assertThat(view.attempts()).hasSize(1);
            assertThat(view.attempts().getFirst().recipientAddress()).isEqualTo("receiver@example.test");
            assertThat(view.attempts().getFirst().subject()).isEqualTo("QSL");
            assertThat(view.attempts().getFirst().body()).isEqualTo("Hello");
        } else {
            assertThat(view.suggestedRecipientAddress()).isNull();
            assertThat(view.attempts()).isEmpty();
            assertThat(JsonUtils.objectToJson(view)).doesNotContain("receiver@example.test", "sender@example.test",
                "\"recipientAddress\"", "\"subject\"", "\"body\"");
        }
    }

    @Test
    void sendCandidatesReturnCurrentMailboxAndVersionOnlyWithContinuationPermission() {
        var source = JsonUtils.mapper().<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(qso);
        ((com.fasterxml.jackson.databind.node.ObjectNode) source.at("/spec/fields")).put("call", "BB2BB/MM");
        qso = JsonUtils.jsonToObject(source.toString(), Qso.class);
        var card = createCard();
        attempts.add(attempt(card, EqslSendAttempt.State.UNKNOWN));
        var records = mock(CardRecordsQuery.class);
        var listQuery = CardQuery.page(1, 20);
        var summary = new CardRecordsQuery.ElectronicRecord("card-a", SCOPE, "qso-a", "alice", Instant.EPOCH,
            false, new CardRecordsQuery.Electronic(false, EqslSendAttempt.State.UNKNOWN, null, false, "卡图"), null);
        when(records.listUnsent(alice, SCOPE, listQuery))
            .thenReturn(Mono.just(new CardRecordsQuery.Records(List.of(summary), 1, 20, 1)));
        when(profiles.contact(alice, "BB2BB"))
            .thenReturn(Mono.just(new SharedProfileService.Contact("profile-b", "profile@example.test")));
        var candidates = new EqslSendCandidates(records, service, callsigns, operations);
        var selection = candidates.list(alice, SCOPE, listQuery, false).block().items().getFirst().selection();
        assertThat(selection.suggestedRecipientAddress()).isEqualTo("profile@example.test");
        assertThat(selection.recipientSubject()).isEqualTo("BB2BB");
        assertThat(card.getCurrentSnapshot().qso().data().call()).isEqualTo("BB2BB/MM");
        assertThat(selection.recipientProfileId()).isEqualTo("profile-b");
        assertThat(selection.version()).isEqualTo(card.getMetadata().getVersion());
        assertThat(selection.businessRevision()).isEqualTo(card.getBusinessRevision());
        assertThat(selection.duplicateRiskRequired()).isTrue();
        assertThat(selection.unavailableReason()).isNull();

        when(profiles.contact(alice, "BB2BB")).thenReturn(Mono.just(new SharedProfileService.Contact("profile-b", null)));
        var withoutEmail = candidates.list(alice, SCOPE, listQuery, false).block().items().getFirst().selection();
        assertThat(withoutEmail.suggestedRecipientAddress()).isNull();
        assertThat(withoutEmail.recipientProfileId()).isEqualTo("profile-b");

        when(profiles.contact(alice, "BB2BB")).thenReturn(Mono.empty());
        var withoutProfile = candidates.list(alice, SCOPE, listQuery, false).block().items().getFirst().selection();
        assertThat(withoutProfile.recipientSubject()).isEqualTo("BB2BB");
        assertThat(withoutProfile.recipientProfileId()).isNull();

        when(images.view(any(CardImage.class))).thenReturn(Mono.just(
            new CardImageService.ImageView("generated", "/upload/generated.png", null, "原图片附件不存在")));
        assertThat(candidates.list(alice, SCOPE, listQuery, false).block().items().getFirst()
            .selection().unavailableReason()).isEqualTo("原图片附件不存在");

        when(callsigns.cardPermissions(eq(alice), any(CallsignInstance.class))).thenReturn(Mono.just(
            new ApiModels.InstancePermissions(false, false, false, false, false, true, false, false, false,
                false, false, false, false, false, true)));
        var readOnly = candidates.list(alice, SCOPE, listQuery, false).block();
        assertThat(readOnly.items().getFirst().selection()).isNull();
        assertThat(JsonUtils.objectToJson(readOnly)).doesNotContain("profile@example.test");
    }

    @Test
    void scopeAndCurrentPermissionChecksRemainRequiredForReadContinuationAndReplay() {
        var card = createCard(); var command = rebuild(card);
        service.rebuild(alice, SCOPE, "card-a", command).block();
        fails(404, () -> service.get(alice, "another-instance", "card-a").block());
        p03 = false;
        assertThat(service.forSend(alice, SCOPE, "card-a").block()).isNotNull();
        fails(403, () -> service.rebuild(alice, SCOPE, "card-a", command).block());
        revoked = true;
        fails(403, () -> service.get(alice, SCOPE, "card-a").block());
        fails(403, () -> service.forSend(alice, SCOPE, "card-a").block());
    }

    private EqslCard createCard() { return service.commitNew(alice, SCOPE, "card-a", snapshot("original", "digest")).block(); }
    private EqslCardModels.Rebuild rebuild(EqslCard card) {
        return new EqslCardModels.Rebuild(UUID.randomUUID().toString(), card.getMetadata().getVersion(), card.getBusinessRevision(), "template-a");
    }
    private EqslCard.Snapshot snapshot(String id, String digest) {
        return new EqslCard.Snapshot(id, digest, new EqslCard.QsoSnapshot("qso-a", qso.getBusinessRevision(), ApiModels.QsoView.from(qso)),
            template, png, "alice", Instant.EPOCH);
    }
    private EqslSendAttempt attempt(EqslCard card, EqslSendAttempt.State state) {
        var attempt = new EqslSendAttempt(); attempt.setMetadata(RequestIdentity.metadata("attempt")); attempt.setState(state);
        attempt.setSpec(new EqslSendAttempt.Spec(SCOPE, "card-a", "task", 1, card.getCurrentSnapshot(),
            new EqslMailTemplate.Snapshot("mail", "revision", "邮件", "QSL", "Hello"), "receiver@example.test", "QSL", "Hello",
            "sender@example.test", "Station", "alice", Instant.EPOCH));
        if (state == EqslSendAttempt.State.ACCEPTED) { attempt.setAcceptedAt(Instant.EPOCH); }
        return attempt;
    }
    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0); events.putIfAbsent(event.id(), event);
        }));
    }
    private Mono<CallsignInstance> access(CallsignInstance instance) { return revoked ? denied() : Mono.just(instance); }
    private static <T> Mono<T> denied() { return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "当前无权")); }
    private static EqslCard copy(EqslCard value) { return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), EqslCard.class); }
    private static Qso qso() {
        var value = new Qso(); value.setMetadata(RequestIdentity.metadata("qso-a")); value.getMetadata().setVersion(1L);
        value.setBusinessRevision("qso-revision");
        value.setSpec(new Qso.Spec(SCOPE, "activity", new QsoFields(LocalDate.of(2026, 11, 24), "120000", "AA1AA", "BB2BB",
            "SSB", "20m", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null),
            "alice", Instant.EPOCH, "alice", Instant.EPOCH));
        return value;
    }
    private static void fails(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
