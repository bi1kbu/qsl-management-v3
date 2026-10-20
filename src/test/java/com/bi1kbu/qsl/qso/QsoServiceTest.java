package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class QsoServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final CallsignService callsigns = mock(CallsignService.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final QsoOperations operations = new QsoOperations();
    private final QsoService service = new QsoService(client, callsigns, audit, operations);
    private final Actor alice = new Actor("alice", false, true);
    private final Actor admin = new Actor("admin", true, false);
    private final Map<String, Qso> records = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        successfulAudit();
        when(client.fetch(eq(Qso.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(records.get(invocation.getArgument(1)))));
        when(client.create(any(Qso.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), true)));
        successfulUpdates();
        for (String id : new String[] {"instance-a", "instance-b"}) {
            var instance = mock(CallsignInstance.class);
            var spec = mock(CallsignInstance.Spec.class);
            when(instance.getSpec()).thenReturn(spec);
            when(spec.defaultActivityId()).thenReturn("default-" + id);
            when(callsigns.requireAccessible(alice, id)).thenReturn(Mono.just(instance));
            when(callsigns.requireAccessible(admin, id)).thenReturn(Mono.just(instance));
        }
    }

    @Test
    void duplicateCreateKeepsOriginalActorPrecisionAndOneAudit() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", request).block();
        var equivalent = request(request.requestId(), "BG4ABC", "14.0740");
        assertThat(service.create(alice, "instance-a", equivalent).block()).isEqualTo(original);
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
        var event = events.values().iterator().next();
        assertThat(event.action()).isEqualTo("CREATE");
        assertThat(event.actor()).isEqualTo(original.createdBy()).isEqualTo("alice");
        assertThat(event.occurredAt()).isEqualTo(original.createdAt());
        assertThat(original.freq()).isEqualTo("14.074");
        assertThat(original.timeOn()).isEqualTo("12:34");
        assertThat(original.activityId()).isEqualTo("default-instance-a");
        assertThat(original.auditPending()).isFalse();
        assertThat(records.get(original.qsoId()).getSpec().fields().qsoDate())
            .isEqualTo(LocalDate.of(2026, 10, 17));
        assertStatus(409, () -> service.create(alice, "instance-a",
            request(request.requestId(), "BG5XYZ")).block());
    }

    @Test
    void originalCreateReplayReturnsEditedCurrentRecordWithoutUndoingIt() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", request).block();
        var edited = service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(request.requestId(), "BG5XYZ"))).block();
        assertThat(service.create(alice, "instance-a", request).block()).isEqualTo(edited);
        assertThat(events).hasSize(2);
        assertThat(edited.createdBy()).isEqualTo("alice");
        assertThat(edited.updatedBy()).isEqualTo("admin");
        assertThat(edited.createdAt()).isEqualTo(original.createdAt());
        assertStatus(409, () -> service.create(alice, "instance-a",
            request(request.requestId(), "BG5XYZ")).block());
    }

    @Test
    void sameTextAndRequestKeyCannotMergeDifferentInstanceBusiness() {
        var request = request(UUID.randomUUID().toString(), "BG4ABC");
        var one = service.create(alice, "instance-a", request).block();
        var two = service.create(alice, "instance-b", request).block();
        assertThat(one.qsoId()).isNotEqualTo(two.qsoId());
        assertThat(one.callsignId()).isEqualTo("instance-a");
        assertThat(two.callsignId()).isEqualTo("instance-b");
        assertThat(records).hasSize(2);
    }

    @Test
    void authorizationFailureCannotReadWriteOrRetryQso() {
        when(callsigns.requireAccessible(alice, "private-instance")).thenReturn(Mono.error(
            new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问")));
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        assertStatus(403, () -> service.create(alice, "private-instance", input).block());
        assertStatus(403, () -> service.get(alice, "private-instance", "qso").block());
        assertStatus(403, () -> service.edit(alice, "private-instance", "qso", edit(1L, input)).block());
        assertStatus(403, () -> service.retryAudit(alice, "private-instance", "qso").block());
        assertStatus(403, () -> service.list(alice, "private-instance", 1, 20).block());
        assertStatus(403, () -> service.pending(alice, "private-instance", 1, 20).block());
        verify(client, never()).fetch(eq(Qso.class), anyString());
        verify(client, never()).create(any(Qso.class));
        verify(client, never()).update(any(Qso.class));
    }

    @Test
    void foreignObjectIsNotEditableEvenWhenBothInstancesAreAccessible() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        assertStatus(404, () -> service.get(alice, "instance-b", original.qsoId()).block());
        assertStatus(404, () -> service.edit(alice, "instance-b", original.qsoId(),
            edit(original.version(), input)).block());
        assertStatus(404, () -> service.retryAudit(alice, "instance-b", original.qsoId()).block());
        assertThat(service.get(alice, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(events).hasSize(1);
    }

    @Test
    void manualEditClearsOptionalValuesAndRecordsOnlyActualFieldChanges() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var replacement = new ApiModels.EditQso(original.version(), "2026-10-18", "00:00:01",
            "BI1KBU/M", "BG4ABC", "FT8", "20m", null, "北京", null, null,
            "新通信地址", null);
        var edited = service.edit(admin, "instance-a", original.qsoId(), replacement).block();
        assertThat(edited.callsignId()).isEqualTo(original.callsignId());
        assertThat(edited.activityId()).isEqualTo(original.activityId());
        assertThat(edited.createdAt()).isEqualTo(original.createdAt());
        assertThat(edited.createdBy()).isEqualTo(original.createdBy());
        assertThat(edited.timeOn()).isEqualTo("00:00:01");
        assertThat(edited.freq()).isNull();
        assertThat(edited.qth()).isNull();
        assertThat(edited.address()).isEqualTo("新通信地址");
        assertThat(edited.version()).isGreaterThan(original.version());
        var event = events.get(original.qsoId() + ":edit:" + original.version());
        assertThat(event.action()).isEqualTo("MANUAL_UPDATE");
        assertThat(event.actor()).isEqualTo(edited.updatedBy()).isEqualTo("admin");
        assertThat(event.occurredAt()).isEqualTo(edited.updatedAt());
        assertThat(event.changes()).containsExactly(
            new AuditEvent.Change("qsoDate", "2026-10-17", "2026-10-18"),
            new AuditEvent.Change("timeOn", "12:34", "00:00:01"),
            new AuditEvent.Change("stationCallsign", "BI1KBU/P", "BI1KBU/M"),
            new AuditEvent.Change("freq", "14.074", null),
            new AuditEvent.Change("myGridsquare", "OM89", null),
            new AuditEvent.Change("qth", "上海", null),
            new AuditEvent.Change("address", null, "新通信地址"),
            new AuditEvent.Change("gridsquare", "PM01", null));
    }

    @Test
    void noChangeAndOrdinaryReadDoNotChangeVersionBusinessMetadataOrAudit() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var noChange = edit(original.version(), request(input.requestId(), "BG4ABC", "14.0740"));
        assertThat(service.edit(admin, "instance-a", original.qsoId(), noChange).block()).isEqualTo(original);
        assertThat(service.get(admin, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(service.retryAudit(admin, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(events).hasSize(1);
    }

    @Test
    void invalidVersionAndIncompleteManualEditCannotChangeCurrentFacts() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        for (Long version : new Long[] {null, -1L}) {
            assertStatus(400, () -> service.edit(alice, "instance-a", original.qsoId(), edit(version, input)).block());
        }
        assertStatus(409, () -> service.edit(alice, "instance-a", original.qsoId(),
            edit(original.version() - 1, input)).block());
        var incomplete = new ApiModels.EditQso(original.version(), input.qsoDate(), input.timeOn(),
            input.stationCallsign(), input.call(), input.mode(), input.band(), input.freq(),
            null, null, input.qth(), input.address(), input.gridsquare());
        assertStatus(400, () -> service.edit(alice, "instance-a", original.qsoId(), incomplete).block());
        assertThat(service.get(alice, "instance-a", original.qsoId()).block()).isEqualTo(original);
        assertThat(events).hasSize(1);
    }

    @Test
    void actualStorageCasConflictReturns409AndDoesNotPauseLaterOperations() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        var changed = edit(original.version(), request(input.requestId(), "BG5XYZ"));
        when(client.update(any(Qso.class))).thenReturn(Mono.error(new OptimisticLockingFailureException("race")));
        assertStatus(409, () -> service.edit(alice, "instance-a", original.qsoId(), changed).block());
        assertThat(service.get(alice, "instance-a", original.qsoId()).block()).isEqualTo(original);
        successfulUpdates();
        assertThat(service.edit(alice, "instance-a", original.qsoId(), changed).block().call()).isEqualTo("BG5XYZ");
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainBusinessWriteReportsFailureAndRequiresIndexRecovery(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        when(client.create(any(Qso.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (afterCommit) persist(invocation.getArgument(0), true);
            return Mono.error(new IllegalStateException("create outcome unknown"));
        }));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        assertThat(records).hasSize(afterCommit ? 1 : 0);
        assertThat(events).isEmpty();
        assertStatus(503, () -> service.list(alice, "instance-a", 1, 20).block());
        assertStatus(503, () -> service.pending(alice, "instance-a", 1, 20).block());
        if (afterCommit) {
            var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
            var current = service.get(alice, "instance-a", id).block();
            assertThat(current.auditPending()).isTrue();
            operations.indexesReady();
            var recovered = service.create(alice, "instance-a", input).block();
            assertThat(recovered.auditPending()).isFalse();
            assertThat(recovered.createdAt()).isEqualTo(current.createdAt());
            assertThat(records).hasSize(1);
            assertThat(events).hasSize(1);
        }
    }

    @Test
    void auditFailureLeavesDiscoverablePendingCreateAndOriginalActorSurvivesRecovery() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var before = service.get(alice, "instance-a", id).block();
        assertThat(before.auditPending()).isTrue();
        var pending = records.get(id).getPendingAudit();
        assertStatus(409, () -> service.edit(alice, "instance-a", id, edit(before.version(), input)).block());
        successfulAudit();
        var recovered = service.retryAudit(admin, "instance-a", id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.createdAt()).isEqualTo(before.createdAt());
        assertThat(recovered.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(recovered.updatedBy()).isEqualTo(before.updatedBy());
        assertThat(events.values()).containsExactly(pending);
        assertThat(service.retryAudit(admin, "instance-a", id).block()).isEqualTo(recovered);
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(recovered);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainEditCanBeInspectedWithoutAssumingWhetherItCommitted(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        when(client.update(any(Qso.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (afterCommit) persist(invocation.getArgument(0), false);
            return Mono.error(new IllegalStateException("edit outcome unknown"));
        }));
        assertStatus(503, () -> service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(input.requestId(), "BG5XYZ"))).block());
        var inspected = service.get(alice, "instance-a", original.qsoId()).block();
        assertThat(inspected.call()).isEqualTo(afterCommit ? "BG5XYZ" : "BG4ABC");
        assertThat(inspected.auditPending()).isEqualTo(afterCommit);
        assertThat(inspected.createdAt()).isEqualTo(original.createdAt());
        assertThat(events).hasSize(1);
        assertStatus(503, () -> service.list(alice, "instance-a", 1, 20).block());
        successfulUpdates();
        operations.indexesReady();
        var recovered = service.retryAudit(alice, "instance-a", original.qsoId()).block();
        assertThat(recovered.call()).isEqualTo(inspected.call());
        assertThat(recovered.updatedAt()).isEqualTo(inspected.updatedAt());
        assertThat(recovered.auditPending()).isFalse();
        assertThat(events).hasSize(afterCommit ? 2 : 1);
    }

    @Test
    void pendingEditCannotBeOverwrittenAndOriginalCreateDoesNotReapplyOrAcknowledgeIt() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var original = service.create(alice, "instance-a", input).block();
        when(audit.append(any())).thenReturn(Mono.error(new IllegalStateException("audit offline")));
        assertStatus(503, () -> service.edit(admin, "instance-a", original.qsoId(),
            edit(original.version(), request(input.requestId(), "BG5XYZ"))).block());
        var before = service.get(alice, "instance-a", original.qsoId()).block();
        assertThat(before.call()).isEqualTo("BG5XYZ");
        assertThat(before.auditPending()).isTrue();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(before);
        var pending = records.get(original.qsoId()).getPendingAudit();
        assertStatus(409, () -> service.edit(alice, "instance-a", before.qsoId(), edit(before.version(), input)).block());
        successfulAudit();
        var after = service.retryAudit(alice, "instance-a", before.qsoId()).block();
        assertThat(after.updatedBy()).isEqualTo("admin");
        assertThat(after.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(after.call()).isEqualTo(before.call());
        assertThat(events.values()).contains(pending);
        assertThat(service.retryAudit(alice, "instance-a", before.qsoId()).block()).isEqualTo(after);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lostAuditAckIsNotSuccessAndRecoveryDoesNotDuplicateAudit(boolean afterCommit) {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var fail = new AtomicBoolean(true);
        when(client.update(any(Qso.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            Qso qso = invocation.getArgument(0);
            if (qso.getPendingAudit() == null && fail.getAndSet(false)) {
                if (afterCommit) persist(qso, false);
                throw new IllegalStateException("ack outcome unknown");
            }
            return persist(qso, false);
        }));
        assertStatus(503, () -> service.create(alice, "instance-a", input).block());
        var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var before = service.get(alice, "instance-a", id).block();
        assertThat(before.auditPending()).isEqualTo(!afterCommit);
        assertThat(events).hasSize(1);
        assertStatus(503, () -> service.retryAudit(alice, "instance-a", id).block());
        operations.indexesReady();
        var after = service.retryAudit(admin, "instance-a", id).block();
        assertThat(after.auditPending()).isFalse();
        assertThat(after.createdBy()).isEqualTo(before.createdBy());
        assertThat(after.createdAt()).isEqualTo(before.createdAt());
        assertThat(after.updatedAt()).isEqualTo(before.updatedAt());
        assertThat(events).hasSize(1);
    }

    @Test
    void legacyFirstEditCapturesOriginalCreateDigestWithoutInventingOldAudit() {
        var input = request(UUID.randomUUID().toString(), "BG4ABC");
        var id = RequestIdentity.name("qso", "instance-a:alice", input.requestId());
        var legacy = new Qso();
        legacy.setMetadata(RequestIdentity.metadata(id));
        legacy.getMetadata().setVersion(5L);
        Instant created = Instant.parse("2026-10-18T01:00:00Z");
        legacy.setSpec(new Qso.Spec("instance-a", "default-instance-a", QsoInput.validate(input),
            "alice", created, "alice", created));
        records.put(id, copy(legacy));
        var unchanged = service.edit(admin, "instance-a", id, edit(5L, input)).block();
        assertThat(unchanged.version()).isEqualTo(5L);
        assertThat(records.get(id).getCreationDigest()).isNull();
        var changed = service.edit(admin, "instance-a", id,
            edit(5L, request(input.requestId(), "BG5XYZ"))).block();
        assertThat(records.get(id).getCreationDigest()).isNotBlank();
        assertThat(service.create(alice, "instance-a", input).block()).isEqualTo(changed);
        assertThat(events.values()).extracting(AuditEvent::action).containsExactly("MANUAL_UPDATE");
        assertThat(changed.createdAt()).isEqualTo(created);
    }

    private void successfulUpdates() {
        when(client.update(any(Qso.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0), false)));
    }

    private void successfulAudit() {
        when(audit.append(any(AuditEvent.class))).thenAnswer(invocation -> Mono.fromRunnable(() -> {
            AuditEvent event = invocation.getArgument(0);
            var previous = events.putIfAbsent(event.id(), event);
            assertThat(previous == null || previous.equals(event)).isTrue();
        }));
    }

    private Qso persist(Qso qso, boolean creating) {
        Qso saved = copy(qso);
        if (creating) {
            saved.getMetadata().setVersion(1L);
        } else {
            var previous = records.get(saved.getMetadata().getName());
            if (!previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(saved.getMetadata().getName(), copy(saved));
        return copy(saved);
    }

    private static Qso copy(Qso qso) {
        return qso == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(qso), Qso.class);
    }

    private static ApiModels.EditQso edit(Long version, ApiModels.CreateQso input) {
        return new ApiModels.EditQso(version, input.qsoDate(), input.timeOn(), input.stationCallsign(),
            input.call(), input.mode(), input.band(), input.freq(), input.myCity(), input.myGridsquare(),
            input.qth(), input.address(), input.gridsquare());
    }

    private static ApiModels.CreateQso request(String requestId, String call) {
        return request(requestId, call, "14.074000");
    }

    private static ApiModels.CreateQso request(String requestId, String call, String frequency) {
        return new ApiModels.CreateQso(requestId, "2026-10-17", "12:34", "BI1KBU/P", call,
            "FT8", "20m", frequency, "北京", "OM89", "上海", null, "PM01");
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
