package com.bi1kbu.qsl.importlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.clearInvocations;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.qso.SourceIdentity;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class ImportReviewServiceTest {
    private static final Instant ACCOUNT_CREATED = Instant.parse("2026-10-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2026-10-23T10:00:00Z");
    private static final String CALLSIGN = "callsign-a";
    private static final String BATCH_ID = "batch-review";

    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AccessControl access = mock(AccessControl.class);
    private final QsoService qsos = mock(QsoService.class);
    private final QsoImportMutations mutations = mock(QsoImportMutations.class);
    private final ImportSources sources = mock(ImportSources.class);
    private final ImportOperations operations = new ImportOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter audit = mock(AuditWriter.class);
    private final Actor alice = new Actor("alice", false, true, true);
    private final Actor restorer = new Actor("restorer", false, true, true);
    private final Map<String, ImportBatch> batches = new HashMap<>();
    private final Map<String, ImportEntry> entries = new HashMap<>();
    private final Map<String, Qso> qsosById = new HashMap<>();
    private final List<Qso> qsoQueryResults = new ArrayList<>();
    private final Map<String, AuditEvent> auditEvents = new HashMap<>();
    private ImportReviewService service;

    @BeforeEach
    void setUp() {
        service = new ImportReviewService(client, callsigns, access, qsos, mutations, sources, operations, audit);
        operations.start();
        when(callsigns.requireOperation(any(Actor.class), eq(CALLSIGN), eq(PermissionNode.P02)))
                .thenReturn(Mono.just(mock(CallsignInstance.class)));
        when(client.fetch(eq(ImportBatch.class), anyString())).thenAnswer(call ->
                Mono.defer(() -> Mono.justOrEmpty(batches.get(call.getArgument(1)))));
        when(client.fetch(eq(ImportEntry.class), anyString())).thenAnswer(call ->
                Mono.defer(() -> Mono.justOrEmpty(entries.get(call.getArgument(1)))));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call ->
                Mono.defer(() -> Mono.justOrEmpty(qsosById.get(call.getArgument(1)))));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> Mono.just(user(call.getArgument(1))));
        when(client.update(any(ImportEntry.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0))));
        when(client.listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call ->
                Mono.just(new ListResult<>(1, 20, qsoQueryResults.size(), List.copyOf(qsoQueryResults))));
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(
                "alice".equals(call.getArgument(0)) ? alice : restorer));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            AuditEvent previous = auditEvents.putIfAbsent(event.id(), event);
            if (previous != null && !previous.equals(event)) throw new IllegalStateException("audit event changed on retry");
        }));
        when(sources.values(any(ImportBatch.class), any(ImportEntry.class))).thenReturn(Mono.just(List.of()));
        when(sources.values(any(Qso.class))).thenReturn(Mono.just(List.of()));
        when(mutations.create(any(Actor.class), anyString(), anyString(), anyString(), anyString(), any(QsoFields.class),
                any(ImportOrigin.class), any(), anyList(), any(Instant.class)))
                .thenAnswer(call -> Mono.just(new QsoImportMutations.FillResult(call.getArgument(3), List.of(), false)));
        when(mutations.merge(any(Actor.class), anyString(), anyString(), any(), anyString(), any(QsoFields.class),
                any(ImportOrigin.class), any(), anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any(Instant.class)))
                .thenAnswer(call -> Mono.just(new QsoImportMutations.FillResult(call.getArgument(2), List.of(), false)));
        when(mutations.recover(any(Actor.class), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
    }

    @Test
    void reviewOfPendingDecisionDoesNotPreviewAgain() {
        var batch = batch();
        var entry = entry(batch, 21, ImportEntry.State.REVIEW, null);
        entry.setDecision(new ImportReviewModels.Decision("pending-command", ImportReviewModels.Action.NEW,
                null, null, Map.of(), Map.of(), false, "alice", ACCOUNT_CREATED, NOW, null));

        var review = service.review(alice, CALLSIGN, BATCH_ID, 21, null, 1, 20).block();

        assertThat(review.decisionPending()).isTrue();
        assertThat(review.preview()).isNull();
        assertThat(review.candidates().items()).isEmpty();
        verify(mutations, never()).preview(any(), anyString(), anyString(), any(), any(), any(), anyList(), anyList());
    }

    @Test
    void sourceBoundDeletedTargetMovesToReviewWithoutChangingTheBinding() {
        var batch = batch();
        var entry = entry(batch, 1, ImportEntry.State.READY, identity("source-1"));
        var deleted = qso("deleted-qso", true);
        qsoQueryResults.add(deleted);
        qsosById.put(deleted.getMetadata().getName(), deleted);

        ImportEntry result = service.process(batch, alice, entry).block();

        assertThat(result.getState()).isEqualTo(ImportEntry.State.REVIEW);
        assertThat(result.getQsoId()).isNull();
        assertThat(result.getSourceIdentity()).isEqualTo(entry.getSourceIdentity());
        assertThat(result.getError()).contains("已软删除");
        verify(mutations, never()).create(any(), anyString(), anyString(), anyString(), anyString(), any(), any(), any(), anyList(), any());
        verify(mutations, never()).merge(any(), anyString(), anyString(), any(), anyString(), any(), any(), any(), anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any());
    }

    @Test
    void sourceConflictMovesToReviewWithoutWritingEitherQso() {
        var batch = batch();
        var entry = entry(batch, 2, ImportEntry.State.READY, identity("source-2"));
        var target = qso("bound-qso", false);
        qsoQueryResults.add(target);
        qsosById.put(target.getMetadata().getName(), target);
        when(mutations.preview(any(Actor.class), eq(CALLSIGN), eq("bound-qso"), any(QsoFields.class),
                any(ImportOrigin.class), any(SourceIdentity.class), anyList(), anyList()))
                .thenReturn(Mono.just(new QsoImportMutations.MergePreview(ApiModels.QsoView.from(target),
                        List.of(new QsoFieldMerge.Diff("qth", "old", "new", QsoFieldMerge.DiffKind.CONFLICT)),
                        List.of(), false, null, target.getBusinessRevision())));

        ImportEntry result = service.process(batch, alice, entry).block();

        assertThat(result.getState()).isEqualTo(ImportEntry.State.REVIEW);
        assertThat(result.getError()).contains("逐项核对");
        verify(mutations, never()).merge(any(), anyString(), anyString(), any(), anyString(), any(), any(), any(), anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any());
        verify(mutations, never()).create(any(), anyString(), anyString(), anyString(), anyString(), any(), any(), any(), anyList(), any());
    }

    @Test
    void weakCandidateWithoutSourceIdentityStaysReviewInsteadOfAutoMerging() {
        var batch = batch();
        var entry = entry(batch, 3, ImportEntry.State.READY, null);
        qsoQueryResults.add(qso("similar-qso", false));

        ImportEntry result = service.process(batch, alice, entry).block();

        assertThat(result.getState()).isEqualTo(ImportEntry.State.REVIEW);
        assertThat(result.getError()).contains("不能证明是同一次通联");
        verify(mutations, never()).merge(any(), anyString(), anyString(), any(), anyString(), any(), any(), any(), anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any());
    }

    @Test
    void exactSourceVersionAutomaticallyFinishesAsDuplicateAndKeepsTargetFacts() {
        var batch = batch();
        var entry = entry(batch, 4, ImportEntry.State.READY, identity("source-exact"));
        var target = qso("exact-target", false);
        qsoQueryResults.add(target);
        qsosById.put(target.getMetadata().getName(), target);
        var mergePreview = new QsoImportMutations.MergePreview(ApiModels.QsoView.from(target), List.of(), List.of(), true, null, target.getBusinessRevision());
        when(mutations.preview(any(Actor.class), eq(CALLSIGN), eq("exact-target"), any(QsoFields.class),
                any(ImportOrigin.class), any(SourceIdentity.class), anyList(), anyList())).thenReturn(Mono.just(mergePreview));
        when(mutations.merge(any(Actor.class), eq(CALLSIGN), eq("exact-target"), any(), anyString(), any(QsoFields.class),
                any(ImportOrigin.class), any(SourceIdentity.class), anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any(Instant.class)))
                .thenReturn(Mono.just(new QsoImportMutations.FillResult("exact-target", List.of(), false)));
        QsoFields original = target.getSpec().fields();

        ImportEntry result = service.process(batch, alice, entry).block();

        assertThat(result.getState()).isEqualTo(ImportEntry.State.DUPLICATE);
        assertThat(result.getQsoId()).isEqualTo("exact-target");
        assertThat(qsosById.get("exact-target").getSpec().fields()).isEqualTo(original);
        verify(mutations).merge(any(Actor.class), eq(CALLSIGN), eq("exact-target"), any(), anyString(), any(QsoFields.class),
                any(ImportOrigin.class), any(SourceIdentity.class), anyList(), anyList(), eq(Map.of()), eq(Map.of()), anyBoolean(), any(Instant.class));
    }

    @Test
    void anAlreadyBoundSourceCannotBeMovedToNewOrAnotherMergeTarget() {
        var batch = batch();
        var entry = entry(batch, 5, ImportEntry.State.REVIEW, identity("source-bound"));
        var target = qso("bound-target", false);
        qsoQueryResults.add(target);

        assertStatus(409, () -> service.resolve(alice, CALLSIGN, BATCH_ID, 5,
                new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.NEW, null, null, Map.of(), Map.of(), false)).block());
        assertStatus(409, () -> service.resolve(alice, CALLSIGN, BATCH_ID, 5,
                new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.MERGE, "other-target", 1L,
                        Map.of(), Map.of(), false)).block());

        assertThat(entries.get(entry.getMetadata().getName()).decisionPending()).isFalse();
        verify(client, never()).update(any(ImportEntry.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 409})
    void provenUncommittedValidationOrConflictDiscardsDecisionAndReturnsToReview(int status) {
        var batch = batch();
        var entry = entry(batch, 6, ImportEntry.State.REVIEW, null);
        when(mutations.create(any(Actor.class), anyString(), anyString(), anyString(), anyString(), any(QsoFields.class),
                any(ImportOrigin.class), any(), anyList(), any(Instant.class))).thenReturn(Mono.error(
                new ResponseStatusException(HttpStatus.valueOf(status), "command did not commit")));

        var result = service.resolve(alice, CALLSIGN, BATCH_ID, 6,
                new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.NEW, null, null, Map.of(), Map.of(), false)).block();
        var saved = entries.get(entry.getMetadata().getName());

        assertThat(result.state()).isEqualTo(ImportEntry.State.REVIEW.name());
        assertThat(result.decisionPending()).isFalse();
        assertThat(saved.getDecision()).isNull();
        assertThat(saved.getError()).isEqualTo("command did not commit");
        assertThat(auditEvents).isEmpty();
    }

    @Test
    void uncertainMutationFailureRetainsTheExactPendingDecision() {
        var batch = batch();
        var entry = entry(batch, 7, ImportEntry.State.REVIEW, null);
        when(mutations.create(any(Actor.class), anyString(), anyString(), anyString(), anyString(), any(QsoFields.class),
                any(ImportOrigin.class), any(), anyList(), any(Instant.class))).thenReturn(Mono.error(
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "write outcome unknown")));

        assertStatus(503, () -> service.resolve(alice, CALLSIGN, BATCH_ID, 7,
                new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.NEW, null, null, Map.of(), Map.of(), false)).block());
        var saved = entries.get(entry.getMetadata().getName());

        assertThat(saved.decisionPending()).isTrue();
        assertThat(saved.getDecision()).isNotNull();
        assertThat(saved.getState()).isEqualTo(ImportEntry.State.REVIEW);
        assertThat(saved.getPendingAudit()).isNull();
    }

    @Test
    void pendingDecisionRecoversCommittedMutationBeforeLookingUpOriginalActor() {
        var batch = batch();
        var entry = entry(batch, 8, ImportEntry.State.REVIEW, null);
        String targetId = "committed-qso";
        var decision = new ImportReviewModels.Decision("command-committed", ImportReviewModels.Action.NEW,
                targetId, null, Map.of(), Map.of(), false, "alice", ACCOUNT_CREATED, NOW, ImportEntry.State.IMPORTED);
        entry.setDecision(decision);
        entries.put(entry.getMetadata().getName(), entry);
        qsosById.put(targetId, qso(targetId, false));
        when(mutations.recover(eq(restorer), eq(CALLSIGN), eq(targetId), eq(decision.commandId())))
                .thenReturn(Mono.just(new QsoImportMutations.FillResult(targetId, List.of("qth"), true)));

        var result = service.resume(restorer, CALLSIGN, BATCH_ID, 8, 1L).block();

        assertThat(result.state()).isEqualTo(ImportEntry.State.IMPORTED.name());
        assertThat(result.qsoId()).isEqualTo(targetId);
        verify(access, never()).actorFor("alice");
        verify(sources, never()).values(any(ImportBatch.class), any(ImportEntry.class));
    }

    @Test
    void failedResultAuditKeepsTheCommittedDecisionForReceiptRecovery() {
        var batch = batch();
        var entry = entry(batch, 9, ImportEntry.State.REVIEW, null);
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));

        assertThatThrownBy(() -> service.resolve(alice, CALLSIGN, BATCH_ID, 9,
                new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.NEW, null, null, Map.of(), Map.of(), false)).block())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("audit unavailable");
        var saved = entries.get(entry.getMetadata().getName());

        assertThat(saved.getState()).isEqualTo(ImportEntry.State.IMPORTED);
        assertThat(saved.decisionPending()).isTrue();
        assertThat(saved.getDecision()).isNotNull();
        assertThat(saved.getPendingAudit()).isNotNull();
        assertThat(saved.getQsoId()).isEqualTo(saved.getDecision().targetId());

        var committedDecision = saved.getDecision();
        qsosById.put(committedDecision.targetId(), qso(committedDecision.targetId(), false));
        when(mutations.recover(eq(restorer), eq(CALLSIGN), eq(committedDecision.targetId()),
                eq(committedDecision.commandId())))
                .thenReturn(Mono.just(new QsoImportMutations.FillResult(committedDecision.targetId(), List.of(), true)));
        successfulAudit();
        clearInvocations(access);
        var recovered = service.resume(restorer, CALLSIGN, BATCH_ID, 9, saved.getMetadata().getVersion()).block();

        assertThat(recovered.state()).isEqualTo(ImportEntry.State.IMPORTED.name());
        assertThat(recovered.decisionPending()).isFalse();
        assertThat(entries.get(entry.getMetadata().getName()).getDecision()).isEqualTo(committedDecision);
        assertThat(entries.get(entry.getMetadata().getName()).getPendingAudit()).isNull();
        verify(access, never()).actorFor("alice");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void auditOnlyReviewContinuationPreservesFreshReviewWithoutApplyingClearedDecision(boolean background) {
        var batch = batch();
        var entry = entry(batch, 10, ImportEntry.State.REVIEW, null);
        entry.setError("恢复前目标通联已变化，请重新核对");
        var pending = new AuditEvent("restore-review-row-10", NOW, "restorer", CALLSIGN,
            "ImportEntry", entry.getMetadata().getName(), "RESTORE_IMPORT_REVIEW",
            List.of(new AuditEvent.Change("state", "REVIEW", "REVIEW")));
        entry.setPendingAudit(pending);

        if (background) {
            var result = service.process(batch, restorer, entry).block();
            assertThat(result.getState()).isEqualTo(ImportEntry.State.REVIEW);
        } else {
            var result = service.resume(restorer, CALLSIGN, BATCH_ID, 10, 1L).block();
            assertThat(result.state()).isEqualTo(ImportEntry.State.REVIEW.name());
            assertThat(result.decisionPending()).isFalse();
            // Repeating continuation returns the same review without creating another audit.
            service.resume(restorer, CALLSIGN, BATCH_ID, 10, result.version()).block();
        }

        assertThat(entry.getDecision()).isNull();
        assertThat(entry.getPendingAudit()).isNull();
        assertThat(entry.getError()).isEqualTo("恢复前目标通联已变化，请重新核对");
        assertThat(entry.getQsoId()).isNull();
        assertThat(auditEvents).containsEntry(pending.id(), pending);
        verify(audit).append(pending);
        org.mockito.Mockito.verifyNoInteractions(mutations, sources, access);
    }

    @Test
    void confirmedMergeFreezesBusinessRevisionInsteadOfHaloVersion() {
        var batch = batch();
        var entry = entry(batch, 22, ImportEntry.State.REVIEW, null);
        var target = qso("target", false);
        target.getMetadata().setVersion(0L);
        qsosById.put("target", target);
        when(mutations.preview(any(), eq(CALLSIGN), eq("target"), any(), any(), any(), anyList(), anyList()))
            .thenReturn(Mono.just(new QsoImportMutations.MergePreview(ApiModels.QsoView.from(target),
                List.of(), List.of(), false, null, target.getBusinessRevision())));
        when(mutations.merge(any(), eq(CALLSIGN), eq("target"), any(), anyString(), any(), any(), any(),
            anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any()))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "uncertain")));

        assertStatus(503, () -> service.resolve(alice, CALLSIGN, BATCH_ID, 22,
            new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.MERGE, "target", 0L,
                Map.of(), Map.of(), false)).block());

        var saved = entries.get(entry.getMetadata().getName());
        assertThat(saved.getDecision().targetRevision()).isEqualTo(target.getBusinessRevision());
        target.getMetadata().setVersion(8L);
        when(mutations.merge(any(), eq(CALLSIGN), eq("target"), eq(target.getBusinessRevision()), anyString(),
            any(), any(), any(), anyList(), anyList(), anyMap(), anyMap(), anyBoolean(), any()))
            .thenReturn(Mono.just(new QsoImportMutations.FillResult("target", List.of(), false)));
        assertThat(service.resume(alice, CALLSIGN, BATCH_ID, 22, saved.getMetadata().getVersion()).block().state())
            .isEqualTo("MERGED");
    }

    @Test
    void newDecisionStillRejectsAnOutdatedRequestVersionBeforeSaving() {
        var batch = batch();
        var entry = entry(batch, 23, ImportEntry.State.REVIEW, null);
        var target = qso("target", false);
        qsosById.put("target", target);
        when(mutations.preview(any(), eq(CALLSIGN), eq("target"), any(), any(), any(), anyList(), anyList()))
            .thenReturn(Mono.just(new QsoImportMutations.MergePreview(ApiModels.QsoView.from(target),
                List.of(), List.of(), false, null, target.getBusinessRevision())));

        assertStatus(409, () -> service.resolve(alice, CALLSIGN, BATCH_ID, 23,
            new ImportReviewModels.Resolve(1L, ImportReviewModels.Action.MERGE, "target", 0L,
                Map.of(), Map.of(), false)).block());
        assertThat(entry.getDecision()).isNull();
        verify(client, never()).update(any(ImportEntry.class));
    }

    private ImportBatch batch() {
        var batch = new ImportBatch();
        batch.setMetadata(RequestIdentity.metadata(BATCH_ID));
        batch.getMetadata().setVersion(1L);
        batch.setSpec(new ImportBatch.Spec(CALLSIGN, "attachment", "a".repeat(64), "log.adi", "alice", NOW));
        batch.setPrepared(true);
        batch.setFormat(AdifParser.Format.ADI);
        batch.setActivityId("activity-a");
        batches.put(BATCH_ID, batch);
        return batch;
    }

    private ImportEntry entry(ImportBatch batch, int number, ImportEntry.State state, SourceIdentity identity) {
        var entry = new ImportEntry();
        entry.setMetadata(RequestIdentity.metadata(ImportFiles.name("import-row", BATCH_ID + ":" + number)));
        entry.getMetadata().setVersion(1L);
        entry.setSpec(new ImportEntry.Spec(BATCH_ID, CALLSIGN, number, mapping()));
        entry.setState(state);
        entry.setSourceIdentity(identity);
        entries.put(entry.getMetadata().getName(), entry);
        return entry;
    }

    private static AdifMapper.Mapping mapping() {
        return new AdifMapper.Mapping(fields("Imported place", null), List.of(), List.of(),
                List.of(new AdifDocument.Field("CALL", "BG4ABC", null, Map.of())), List.of());
    }

    private static QsoFields fields(String qth, String rig) {
        return new QsoFields(LocalDate.parse("2026-10-20"), "12:34", "BI1KBU/P", "BG4ABC", "FT8", null,
                null, null, null, qth, null, null, null, rig, null, null, null, null, null, null, null);
    }

    private static Qso qso(String id, boolean deleted) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.getMetadata().setVersion(1L);
        qso.setSpec(new Qso.Spec(CALLSIGN, "activity-a", fields("Manual place", "Manual rig"),
                "alice", NOW, "alice", NOW));
        qso.setDeleted(deleted);
        qso.setBusinessRevision("revision-" + id);
        return qso;
    }

    private static SourceIdentity identity(String record) {
        return new SourceIdentity("logger", "APP_RECORD_ID", record);
    }

    private static ImportOrigin origin(ImportBatch batch, ImportEntry entry) {
        return new ImportOrigin(batch.getMetadata().getName(), entry.getSpec().number(), batch.getSpec().sha256(),
                batch.getSpec().filename(), "logger", List.of(), List.of());
    }

    private ImportEntry persist(ImportEntry entry) {
        var saved = copy(entry);
        ImportEntry previous = entries.get(saved.getMetadata().getName());
        saved.getMetadata().setVersion(previous == null ? 1L : previous.getMetadata().getVersion() + 1);
        entries.put(saved.getMetadata().getName(), saved);
        return copy(saved);
    }

    private static ImportEntry copy(ImportEntry entry) {
        return run.halo.app.infra.utils.JsonUtils.jsonToObject(
                run.halo.app.infra.utils.JsonUtils.objectToJson(entry), ImportEntry.class);
    }

    private static User user(String username) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(username));
        user.getMetadata().setCreationTimestamp(ACCOUNT_CREATED);
        user.setSpec(new User.UserSpec());
        return user;
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            AuditEvent previous = auditEvents.putIfAbsent(event.id(), event);
            if (previous != null && !previous.equals(event)) throw new IllegalStateException("audit event changed on retry");
        }));
    }
}
