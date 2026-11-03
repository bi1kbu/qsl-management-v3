package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class QsoImportMutationServiceTest {
    private static final Instant NOW = Instant.parse("2026-10-23T10:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final ActivityService activities = mock(ActivityService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QsoOperations operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final QsoImportMutations mutations = new QsoImportMutations(client, callsigns, activities, operations, audit);
    private final Actor actor = new Actor("alice", false, true, true);
    private final Map<String, Qso> records = new HashMap<>();
    private final List<Qso> bindingResults = new ArrayList<>();
    private final Map<String, AuditEvent> events = new HashMap<>();
    private final Activity activity = activity();

    @BeforeEach
    void setUp() {
        operations.indexesReady();
        when(callsigns.requireOperation(any(Actor.class), anyString(), eq(PermissionNode.P02)))
                .thenReturn(Mono.just(mock(com.bi1kbu.qsl.callsign.CallsignInstance.class)));
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(call ->
                Mono.defer(() -> Mono.justOrEmpty(copy(records.get(call.getArgument(1))))));
        when(client.create(any(Qso.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(Qso.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        when(client.listBy(eq(Qso.class), any(ListOptions.class), any(PageRequest.class))).thenAnswer(call ->
                Mono.just(new ListResult<>(bindingResults.size(), 1, 0, bindingResults.stream().map(QsoImportMutationServiceTest::copy).toList())));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            AuditEvent prior = events.putIfAbsent(event.id(), event);
            if (prior != null && !prior.equals(event)) throw new IllegalStateException("audit event changed on replay");
        }));
        when(activities.useForQso(any(Actor.class), anyString(), anyString(), any(Function.class))).thenAnswer(call -> {
            @SuppressWarnings("unchecked") Function<Activity, Mono<Object>> action = call.getArgument(3);
            return action.apply(activity);
        });
    }

    @Test
    void createWritesReceiptAndAuditAndARepeatedCommandRecoversTheOriginalResult() {
        var origin = origin("batch-create", 1);
        String id = "qso-import-create";
        QsoFields fields = fields("Old QTH", null, null);
        var first = mutations.create(actor, "instance-a", "activity-a", id, "create-command", fields,
                origin, identity("record-create"), List.of(value("APP_VENDOR_NOTE", "source", "M")), NOW).block();

        var replay = mutations.create(actor, "instance-a", "activity-a", id, "create-command", fields,
                origin, identity("record-create"), List.of(value("APP_VENDOR_NOTE", "source", "M")), NOW).block();
        var saved = records.get(id);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(saved.getMutationReceipts()).extracting(QsoMutationReceipt::commandId).containsExactly("create-command");
        assertThat(saved.getRetainedValues()).extracting(AdifRetainedValues.Value::field)
                .extracting(AdifDocument.Field::value).containsExactly("source");
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("CREATE_IMPORT");
        assertThat(saved.getPendingAudit()).isNull();
    }

    @Test
    void fillEmptyOnlyAddsMissingFactsAndSameReceiptCanRecoverAnAuditFailure() {
        Qso qso = stored("qso-fill", fields("Known place", null, null));
        records.put("qso-fill", qso);
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        QsoFields patch = fields("Different place", "Radio", null);

        assertStatus(503, () -> mutations.fillEmpty(actor, "instance-a", "qso-fill", "fill-command", patch,
                "source confirms rig", NOW, false).block());
        var pending = records.get("qso-fill");
        assertThat(pending.getSpec().fields().qth()).isEqualTo("Known place");
        assertThat(pending.getSpec().fields().myRig()).isEqualTo("Radio");
        assertThat(pending.getPendingAudit()).isNotNull();

        String committedRevision = pending.getBusinessRevision();
        successfulAudit();
        var recovered = mutations.recover(actor, "instance-a", "qso-fill", "fill-command").block();
        var repeated = mutations.fillEmpty(actor, "instance-a", "qso-fill", "fill-command", patch,
                "source confirms rig", NOW, false).block();

        assertThat(recovered.replayed()).isTrue();
        assertThat(repeated.replayed()).isTrue();
        assertThat(records.get("qso-fill").getPendingAudit()).isNull();
        assertThat(records.get("qso-fill").getBusinessRevision()).isEqualTo(committedRevision);
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.action()).isEqualTo("FILL_EMPTY");
            assertThat(event.changes()).extracting(AuditEvent.Change::field)
                    .containsExactly("myRig", "completionEvidence");
        });
    }

    @Test
    void emptyPatchDoesNotClearStoredFactsOrCreateAFalseAuditChange() {
        var qso = stored("qso-empty", fields("Known place", "Known rig", null));
        records.put("qso-empty", qso);
        var result = mutations.fillEmpty(actor, "instance-a", "qso-empty", "empty-command",
                fields(null, null, null), "", NOW, false).block();

        assertThat(result.changedFields()).isEmpty();
        assertThat(records.get("qso-empty").getSpec().fields().qth()).isEqualTo("Known place");
        assertThat(records.get("qso-empty").getSpec().fields().myRig()).isEqualTo("Known rig");
        assertThat(records.get("qso-empty").getPendingAudit()).isNull();
        assertThat(events).isEmpty();
    }

    @Test
    void mergeRequiresFieldAndRetainedChoicesAndAuditsTheSelectedValues() {
        var origin = origin("original", 1);
        var existing = value("APP_VENDOR_COLOR", "blue", "S");
        var qso = stored("qso-merge", fields("Existing place", null, null));
        qso.setImportOrigin(origin);
        qso.setRetainedValues(List.of(existing));
        records.put("qso-merge", qso);
        var incoming = fields("Imported place", "Imported rig", null);
        var incomingValue = value("APP_VENDOR_COLOR", "red", "S");
        var nextOrigin = origin("batch-merge", 2);

        assertStatus(400, () -> mutations.merge(actor, "instance-a", "qso-merge", "revision-seed", "merge-no-choice",
                incoming, nextOrigin, null, List.of(incomingValue), List.of(), Map.of(), Map.of(), false, NOW).block());
        var merged = mutations.merge(actor, "instance-a", "qso-merge", "revision-seed", "merge-command", incoming,
                nextOrigin, null, List.of(incomingValue), List.of(), Map.of("qth", QsoFieldMerge.Choice.INCOMING),
                Map.of("APP_VENDOR_COLOR", AdifRetainedValues.Choice.INCOMING), false, NOW).block();
        var saved = records.get("qso-merge");

        assertThat(merged.changedFields()).contains("qth", "myRig", "source.APP_VENDOR_COLOR");
        assertThat(saved.getSpec().fields().qth()).isEqualTo("Imported place");
        assertThat(saved.getSpec().fields().myRig()).isEqualTo("Imported rig");
        assertThat(saved.getRetainedValues()).singleElement().satisfies(value ->
                assertThat(value.field().value()).isEqualTo("red"));
        assertThat(events.values()).extracting(AuditEvent::action).contains("MERGE_IMPORT");
        assertThat(events.values().stream().filter(event -> event.action().equals("MERGE_IMPORT")).findFirst().orElseThrow()
                .changes()).extracting(AuditEvent.Change::field).contains("qth", "source.APP_VENDOR_COLOR");
    }

    @Test
    void mergeTreatsEmptyIncomingRetainedValueAsMissingAndKeepsExistingValue() {
        var qso = stored("qso-retained-empty", fields("Known place", null, null));
        qso.setImportOrigin(origin("original", 1));
        var current = value("APP_VENDOR_NOTE", "kept", "M");
        qso.setRetainedValues(List.of(current));
        records.put("qso-retained-empty", qso);
        var result = mutations.merge(actor, "instance-a", "qso-retained-empty", "revision-seed", "empty-import",
                fields(null, null, null), origin("incoming", 2), null,
                List.of(value("APP_VENDOR_NOTE", "", "M")), List.of(), Map.of(), Map.of(), false, NOW).block();

        assertThat(records.get("qso-retained-empty").getRetainedValues()).containsExactly(current);
        assertThat(result.changedFields()).doesNotContain("source.APP_VENDOR_NOTE");
    }

    @Test
    void sameSourceVersionDoesNotOverwriteLaterManualEdits() {
        var identity = identity("record-repeat");
        var imported = fields("Imported place", "Imported rig", null);
        var importedValue = value("APP_VENDOR_NOTE", "original", "M");
        var qso = stored("qso-repeat", fields("Manually corrected", "Manual rig", null));
        qso.setImportOrigin(origin("first-batch", 1));
        qso.setRetainedValues(List.of(value("APP_VENDOR_NOTE", "manual retained edit", "M")));
        qso.setImportedSourceVersions(List.of(QsoImportMutations.sourceVersion(identity, imported, List.of(importedValue))));
        records.put("qso-repeat", qso);

        var result = mutations.merge(actor, "instance-a", "qso-repeat", "revision-seed", "repeat-command", imported,
                origin("retry-batch", 4), identity, List.of(importedValue), List.of(), Map.of(), Map.of(), false, NOW).block();

        assertThat(records.get("qso-repeat").getSpec().fields().qth()).isEqualTo("Manually corrected");
        assertThat(records.get("qso-repeat").getSpec().fields().myRig()).isEqualTo("Manual rig");
        assertThat(records.get("qso-repeat").getRetainedValues().getFirst().field().value()).isEqualTo("manual retained edit");
        assertThat(records.get("qso-repeat").getImportedSourceVersions()).hasSize(1);
        assertThat(result.changedFields()).isEmpty();
        assertThat(events.values()).singleElement().satisfies(event -> {
            assertThat(event.action()).isEqualTo("REPEAT_IMPORT");
            assertThat(event.changes()).extracting(AuditEvent.Change::field)
                    .contains("sourceLibrary", "importBatchId");
        });
    }

    @Test
    void deletedOrForeignQsoCannotBeChangedByImport() {
        var deleted = stored("qso-deleted", fields("Known place", null, null));
        deleted.setDeleted(true);
        var deletedOrigin = origin("deleted-batch", 1);
        deleted.setImportOrigin(deletedOrigin);
        records.put("qso-deleted", deleted);
        assertStatus(409, () -> mutations.fillEmpty(actor, "instance-a", "qso-deleted", "fill-deleted",
                fields(null, "Rig", null), "evidence", NOW, false).block());
        assertStatus(409, () -> mutations.create(actor, "instance-a", "activity-a", "qso-deleted",
                "continue-deleted", fields("Different place", null, null), deletedOrigin, null, List.of(), NOW).block());

        var foreign = stored("qso-foreign", fields("Known place", null, null));
        foreign.setSpec(new Qso.Spec("instance-b", "activity-a", foreign.getSpec().fields(),
                "alice", NOW, "alice", NOW));
        records.put("qso-foreign", foreign);
        assertStatus(404, () -> mutations.fillEmpty(actor, "instance-a", "qso-foreign", "fill-foreign",
                fields(null, "Rig", null), "evidence", NOW, false).block());
    }

    @Test
    void reusedSourceIdentityCannotBindToAnotherQso() {
        var identity = identity("record-bound");
        var collision = stored("other-qso", fields("Existing", null, null));
        bindingResults.add(collision);
        var qso = stored("qso-bound", fields("Existing", null, null));
        records.put("qso-bound", qso);

        assertStatus(409, () -> mutations.merge(actor, "instance-a", "qso-bound", "revision-seed", "bound-command",
                fields("Incoming", null, null), origin("batch-bound", 1), identity, List.of(), List.of(),
                Map.of("qth", QsoFieldMerge.Choice.INCOMING), Map.of(), false, NOW).block());
        assertThat(records.get("qso-bound").getSpec().fields().qth()).isEqualTo("Existing");
    }

    @Test
    void frozenRevisionSurvivesHaloVersionResetAndCommittedReplayWinsAfterLaterChange() {
        var qso = stored("qso-reset", fields("Known place", null, null));
        qso.getMetadata().setVersion(0L);
        records.put("qso-reset", qso);
        var incoming = fields(null, "Imported rig", null);
        var source = origin("reset-source", 1);

        var first = mutations.merge(actor, "instance-a", "qso-reset", "revision-seed", "reset-command",
            incoming, source, null, List.of(), List.of(), Map.of(), Map.of(), false, NOW).block();
        assertThat(first.replayed()).isFalse();
        var committed = records.get("qso-reset");
        assertThat(committed.getSpec().fields().myRig()).isEqualTo("Imported rig");
        assertThat(committed.getBusinessRevision()).isNotEqualTo("revision-seed");
        // A later business edit must not prevent recovery of an already committed command.
        committed.setBusinessRevision("revision-later");
        records.put("qso-reset", committed);
        var replay = mutations.merge(actor, "instance-a", "qso-reset", "revision-seed", "reset-command",
            incoming, source, null, List.of(), List.of(), Map.of(), Map.of(), false, NOW).block();
        assertThat(replay.replayed()).isTrue();
        assertThat(records.get("qso-reset").getBusinessRevision()).isEqualTo("revision-later");
    }

    @Test
    void identicalHaloVersionCannotAuthorizeAStaleOrMissingBusinessRevision() {
        var qso = stored("qso-collision", fields("Known place", null, null));
        records.put("qso-collision", qso);
        qso.setBusinessRevision("revision-after-restore-edit");
        for (String expected : new String[] {"revision-seed", null}) {
            assertStatus(409, () -> mutations.merge(actor, "instance-a", "qso-collision", expected,
                "stale-command", fields(null, "Uncommitted rig", null), origin("collision", 1),
                null, List.of(), List.of(), Map.of(), Map.of(), false, NOW).block());
        }
        assertThat(qso.getMetadata().getVersion()).isEqualTo(1L);
        assertThat(qso.getSpec().fields().myRig()).isNull();
        assertThat(qso.getMutationReceipts()).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void receiptOnlyAndRepeatedIdenticalSourceDoNotAdvanceBusinessRevision() {
        var qso = stored("qso-revision-noop", fields("Known place", null, null));
        records.put("qso-revision-noop", qso);
        mutations.fillEmpty(actor, "instance-a", "qso-revision-noop", "no-op-fill",
            fields(null, null, null), "", NOW, false).block();
        assertThat(records.get("qso-revision-noop").getBusinessRevision()).isEqualTo("revision-seed");

        var source = origin("same-source", 1);
        mutations.merge(actor, "instance-a", "qso-revision-noop", "revision-seed", "first-source",
            fields(null, null, null), source, null, List.of(), List.of(), Map.of(), Map.of(), false, NOW).block();
        var firstRevision = records.get("qso-revision-noop").getBusinessRevision();
        mutations.merge(actor, "instance-a", "qso-revision-noop", firstRevision, "second-source",
            fields(null, null, null), source, null, List.of(), List.of(), Map.of(), Map.of(), false, NOW).block();
        assertThat(records.get("qso-revision-noop").getBusinessRevision()).isEqualTo(firstRevision);
    }

    private Qso stored(String id, QsoFields fields) {
        var qso = new Qso();
        qso.setMetadata(RequestIdentity.metadata(id));
        qso.getMetadata().setVersion(1L);
        qso.setBusinessRevision("revision-seed");
        qso.setSpec(new Qso.Spec("instance-a", "activity-a", fields, "alice", NOW, "alice", NOW));
        qso.setImportOrigin(origin("seed-" + id, 1));
        return qso;
    }

    private Qso persist(Qso qso, boolean creating) {
        Qso saved = copy(qso);
        if (creating) saved.getMetadata().setVersion(1L);
        else {
            Qso previous = records.get(saved.getMetadata().getName());
            if (previous == null || !previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(saved.getMetadata().getName(), copy(saved));
        return copy(saved);
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            AuditEvent previous = events.putIfAbsent(event.id(), event);
            if (previous != null && !previous.equals(event)) throw new IllegalStateException("audit event changed on retry");
        }));
    }

    private static QsoFields fields(String qth, String rig, String call) {
        return new QsoFields(LocalDate.parse("2026-10-20"), "12:34", "BI1KBU/P",
                call == null ? "BG4ABC" : call, "FT8", null, null, null, null, qth, null, null,
                null, rig, null, null, null, null, null, null, null);
    }

    private static Activity activity() {
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata("activity-a"));
        activity.setSpec(new Activity.Spec("instance-a", "活动", true, "alice", NOW, "alice", NOW));
        return activity;
    }

    private static ImportOrigin origin(String batch, int record) {
        return new ImportOrigin(batch, record, "a".repeat(64), batch + ".adi", "test",
                List.of(new AdifDocument.Field("CALL", "BG4ABC", null, Map.of())), List.of());
    }

    private static SourceIdentity identity(String recordId) {
        return new SourceIdentity("test-source", "record", recordId);
    }

    private static AdifRetainedValues.Value value(String name, String text, String type) {
        return new AdifRetainedValues.Value(new AdifDocument.Field(name, text, type, Map.of()), null, type);
    }

    private static Qso copy(Qso qso) {
        return qso == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(qso), Qso.class);
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
