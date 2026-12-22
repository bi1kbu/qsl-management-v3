package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.BureauModels.Input;
import com.bi1kbu.qsl.reference.BureauModels.State;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

class BureauServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter writer = mock(AuditWriter.class);
    private final ReferenceOperations operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    private final BureauService service = new BureauService(client, operations, audit, access);
    private final Actor admin = new Actor("admin", false, true, true);
    private final Actor operator = new Actor("operator", false, false, true);
    private final Map<String, Bureau> records = new LinkedHashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(access.actorFor(admin.username())).thenReturn(Mono.just(admin));
        when(access.actorFor(operator.username())).thenReturn(Mono.just(operator));
        when(client.fetch(eq(Bureau.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.create(any(Bureau.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(Bureau.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        successfulAudit();
    }

    @Test
    void storesChineseAndUnknownVerificationWithoutGuessingOrMergingSameName() {
        var first = service.create(admin, input()).block();
        var second = service.create(admin, input()).block();
        assertThat(first.name()).isEqualTo("测试卡片局");
        assertThat(first.addressLine1()).isEqualTo("北京市");
        assertThat(first.addressLine2()).isEqualTo("测试路一号二层");
        assertThat(first.verifiedAt()).isNull();
        assertThat(first.postalCode()).isNull();
        assertThat(first.enabled()).isTrue();
        assertThat(first.canManage()).isTrue();
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(records).hasSize(2);
        assertThat(events.values()).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("admin");
            assertThat(event.callsignId()).isNull();
        });
    }

    @Test
    void createReplayReturnsCurrentRecordAfterEditingAndDifferentPayloadCannotReuseRequestId() {
        var input = input();
        var created = service.create(admin, input).block();
        var edit = new Input(null, created.version(), "新名称", "中国", "新收件人", null, "新地址",
            "100000", "全国", "123", "desk@example.test", "接收说明",
            Instant.parse("2026-10-21T12:00:00Z"), false);
        var edited = service.edit(admin, created.id(), edit).block();
        assertThat(edited.enabled()).isFalse();
        assertThat(edited.createdBy()).isEqualTo(created.createdBy());
        assertThat(service.create(admin, input).block()).isEqualTo(edited);
        assertThat(service.edit(admin, created.id(), new Input(null, edited.version(), edit.name(),
            edit.country(), edit.recipient(), edit.addressLine1(), edit.addressLine2(), edit.postalCode(), edit.serviceArea(),
            edit.phone(), edit.email(), edit.instructions(), edit.verifiedAt(), edit.enabled())).block())
            .isEqualTo(edited);
        assertStatus(409, () -> service.create(admin, new Input(input.requestId(), null, "另一名称",
            input.country(), input.recipient(), input.addressLine1(), input.addressLine2(), null, null, null, null, null, null, true)).block());
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    void requiredPostalFactsRemainRequiredWhenDisabled(int field) {
        String[] fields = {"名称", "国家", "收件人", "地址"};
        fields[field] = " \n ";
        var invalid = new Input(UUID.randomUUID().toString(), null, fields[0], fields[1], fields[2], null, fields[3],
            null, null, null, null, null, null, false);
        assertStatus(400, () -> service.create(admin, invalid).block());
        assertThat(records).isEmpty();
    }

    @Test
    void requiresExplicitEnabledAndRejectsOverlongOrMalformedContactFields() {
        var input = input();
        assertStatus(400, () -> service.create(admin, new Input(input.requestId(), null, input.name(),
            input.country(), input.recipient(), input.addressLine1(), input.addressLine2(), null, null, null, null, null, null, null)).block());
        assertStatus(400, () -> service.create(admin, new Input(input.requestId(), null, "名".repeat(201),
            input.country(), input.recipient(), input.addressLine1(), input.addressLine2(), null, null, null, null, null, null, true)).block());
        assertStatus(400, () -> service.create(admin, new Input(input.requestId(), null, input.name(),
            input.country(), input.recipient(), input.addressLine1(), input.addressLine2(), null, null, null, "invalid email", null,
            null, true)).block());
        assertThat(records).isEmpty();
    }

    @Test
    void acceptsRequiredFieldsAtTheirLengthBoundaries() {
        var value = service.create(admin, new Input(UUID.randomUUID().toString(), null, "名".repeat(200),
            "国".repeat(200), "收".repeat(200), null, "址".repeat(2000), "1".repeat(40), "区".repeat(1000),
            "1".repeat(100), null, "说".repeat(2000), null, false)).block();
        assertThat(value.name()).hasSize(200);
        assertThat(value.addressLine2()).hasSize(2000);
        assertThat(value.enabled()).isFalse();
    }

    @Test
    void operatorReadsButCannotMutateEvenWithAnOldAdministratorActor() {
        var created = service.create(admin, input()).block();
        assertThat(service.get(operator, created.id()).block().canManage()).isFalse();
        when(access.actorFor(admin.username())).thenReturn(Mono.just(new Actor("admin", false, false, true)));
        assertStatus(403, () -> service.create(admin, input()).block());
        assertStatus(403, () -> service.edit(admin, created.id(), input()).block());
        assertStatus(403, () -> service.state(admin, created.id(), new State(created.version(), true)).block());
        assertStatus(403, () -> service.retryAudit(admin, created.id()).block());
        assertThat(service.get(admin, created.id()).block().canManage()).isFalse();
        assertThat(events).hasSize(1);
    }

    @Test
    void removedRoleCannotReadAndCurrentPromotionControlsCapability() {
        var created = service.create(admin, input()).block();
        when(access.actorFor(operator.username())).thenReturn(Mono.just(new Actor("operator", false, true, true)));
        assertThat(service.get(operator, created.id()).block().canManage()).isTrue();
        when(access.actorFor(operator.username())).thenReturn(Mono.just(new Actor("operator", false, false, false)));
        assertStatus(403, () -> service.get(operator, created.id()).block());
        assertStatus(403, () -> service.choices(operator, null, 1, 20).block());
    }

    @Test
    void softDeleteAndRestorePreserveIdentityAndAddressAndVersionConflictsDoNotWrite() {
        var created = service.create(admin, input()).block();
        var deleted = service.state(admin, created.id(), new State(created.version(), true)).block();
        assertThat(deleted.deleted()).isTrue();
        assertThat(deleted.addressLine1()).isEqualTo(created.addressLine1());
        assertThat(deleted.addressLine2()).isEqualTo(created.addressLine2());
        assertThat(deleted.enabled()).isEqualTo(created.enabled());
        assertThat(service.get(operator, created.id()).block().id()).isEqualTo(created.id());
        assertStatus(409, () -> service.state(admin, created.id(), new State(created.version(), false)).block());
        var restored = service.state(admin, created.id(), new State(deleted.version(), false)).block();
        assertThat(restored.deleted()).isFalse();
        assertThat(restored.id()).isEqualTo(created.id());
        assertThat(events).hasSize(3);
    }

    @Test
    void failedAuditRemainsPendingAndManualRetryRetainsOriginalActorAndTime() {
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("offline")));
        var input = input();
        assertStatus(503, () -> service.create(admin, input).block());
        var stored = records.values().iterator().next();
        var event = stored.getPendingAudit();
        assertThat(event).isNotNull();
        assertStatus(409, () -> service.state(admin, stored.getMetadata().getName(),
            new State(stored.getMetadata().getVersion(), true)).block());
        successfulAudit();
        var nextAdmin = new Actor("other-admin", false, true, true);
        when(access.actorFor(nextAdmin.username())).thenReturn(Mono.just(nextAdmin));
        var recovered = service.retryAudit(nextAdmin, stored.getMetadata().getName()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.updatedBy()).isEqualTo("admin");
        assertThat(recovered.updatedAt()).isEqualTo(event.occurredAt());
        assertThat(events.values()).containsExactly(event);
        assertThat(service.create(admin, input).block()).isEqualTo(recovered);
        assertThat(records).hasSize(1);
    }

    @Test
    void storageVersionConflictDoesNotPauseSubsequentReads() {
        var created = service.create(admin, input()).block();
        when(client.update(any(Bureau.class))).thenReturn(Mono.error(new OptimisticLockingFailureException("stale")));
        assertStatus(409, () -> service.state(admin, created.id(), new State(created.version(), true)).block());
        assertThat(service.get(operator, created.id()).block().deleted()).isFalse();
    }

    @Test
    void listingFailureRemainsAnErrorAndInvalidPageNeverQueriesStorage() {
        assertStatus(400, () -> service.choices(operator, null, 1, 101).block());
        verify(client, never()).listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class));
        when(client.listBy(eq(Bureau.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("query unavailable")));
        assertThatThrownBy(() -> service.list(operator, null, null, false, 1, 20).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("query unavailable");
    }

    private void successfulAudit() {
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            var event = (AuditEvent) call.getArgument(0);
            events.putIfAbsent(event.id(), event);
        }));
    }

    private Bureau persist(Bureau source, boolean create) {
        var value = copy(source);
        var previous = records.get(value.getMetadata().getName());
        if (create) {
            if (previous != null) { throw new AssertionError("unexpected duplicate create"); }
            value.getMetadata().setVersion(1L);
        } else {
            if (previous == null || !previous.getMetadata().getVersion().equals(value.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            value.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(value.getMetadata().getName(), copy(value));
        return copy(value);
    }

    private static Bureau copy(Bureau value) {
        return value == null ? null : JSON.readValue(JSON.writeValueAsString(value), Bureau.class);
    }

    private static Input input() {
        return new Input(UUID.randomUUID().toString(), null, "测试卡片局", "中国", "卡片局收件组",
            "北京市", "测试路一号二层", null, null, null, null, null, null, true);
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
