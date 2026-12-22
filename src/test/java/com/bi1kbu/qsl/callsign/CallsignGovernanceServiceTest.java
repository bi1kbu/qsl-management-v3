package com.bi1kbu.qsl.callsign;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class CallsignGovernanceServiceTest {
    private static final Instant CREATED = Instant.parse("2026-10-20T01:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = mock(AccessControl.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final Map<String, CallsignInstance> instances = new HashMap<>();
    private final Map<String, User> users = new HashMap<>();
    private final Map<String, Actor> actors = new HashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private final Actor admin = new Actor("admin", true, true, true);
    private final Actor owner = new Actor("alice", false, true, true);
    private CallsignGovernanceService service;
    private boolean auditFails;

    @BeforeEach
    void storage() {
        var operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        service = new CallsignGovernanceService(client, operations, access, audit);
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("instance-a"));
        instance.getMetadata().setVersion(1L);
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-a", false, true,
            "creator", CREATED, "alice", CREATED, CREATED, 0));
        instance.setCreationDigest("original-request-digest");
        instance.setProfile(new CallsignProfile("OM89", null, "原地址", "原收件人", "100000", "中国", null, null, null, null, null, null, null, null, null));
        instances.put("instance-a", copy(instance));
        var other = copy(instance);
        other.getMetadata().setName("instance-b");
        other.setSpec(new CallsignInstance.Spec("BG4ABC", "bob", "default-b", true, false,
            "bob", CREATED, "bob", CREATED, CREATED, 0));
        instances.put("instance-b", copy(other));
        addUser("bob", true);
        actors.put("admin", admin);
        actors.put("alice", owner);
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(actors.getOrDefault(
            call.getArgument(0), new Actor(call.getArgument(0), false, false, false))));
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call ->
            Mono.justOrEmpty(copy(instances.get(call.getArgument(1)))));
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(users.get(call.getArgument(1))));
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.fromIterable(instances.values()).map(CallsignGovernanceServiceTest::copy));
        when(client.update(any(CallsignInstance.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            var value = copy((CallsignInstance) call.getArgument(0));
            value.getMetadata().setVersion(value.getMetadata().getVersion() + 1);
            instances.put(value.getMetadata().getName(), copy(value));
            return value;
        }));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            if (auditFails) { return Mono.error(new IllegalStateException("audit unavailable")); }
            events.add(call.getArgument(0));
            return Mono.empty();
        }));
    }

    @Test
    void allGovernanceActionsRequireCurrentSuperuserRole() {
        assertStatus(403, () -> service.list(owner).block());
        assertStatus(403, () -> service.get(owner, "instance-a").block());
        assertStatus(403, () -> service.target(owner, "instance-a", "bob").block());
        assertStatus(403, () -> service.changeOwner(owner, "instance-a", change(1L, "bob")).block());
        assertStatus(403, () -> service.retryAudit(owner, "instance-a").block());
        assertStatus(403, () -> service.setBlocked(owner, "instance-a", new GovernanceModels.BlockChange(1L, false)).block());
        actors.put("admin", owner);
        assertStatus(403, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
        assertThat(instances.get("instance-a").getSpec().ownerUsername()).isEqualTo("alice");
        assertThat(events).isEmpty();
    }

    @Test
    void governanceListRejectsUnreadyIndexesInsteadOfReturningIncompleteResults() {
        var unavailable = new CallsignGovernanceService(client, new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance()), access, audit);
        assertStatus(503, () -> unavailable.list(admin).block());
    }

    @Test
    void superuserCanInspectIncompleteBlockedInstancesAndCheckTarget() {
        assertThat(service.list(admin).block().items()).hasSize(2);
        var view = service.get(admin, "instance-a").block();
        assertThat(view.ready()).isFalse();
        assertThat(view.blocked()).isTrue();
        assertThat(service.target(admin, "instance-a", "bob").block())
            .isEqualTo(new GovernanceModels.Target("bob", "bob", CREATED, true));
        actors.put("bob", new Actor("bob", false, false, true));
        assertThat(service.target(admin, "instance-a", "bob").block().eligible()).isFalse();
    }

    @Test
    void successionReplacesOwnerAndInvalidatesAllPriorGrantsInOneInstanceWrite() {
        var before = copy(instances.get("instance-a"));
        var other = JsonUtils.objectToJson(instances.get("instance-b"));
        var result = service.changeOwner(admin, "instance-a", change(1L, "bob")).block();
        var after = instances.get("instance-a");
        assertThat(result.ownerUsername()).isEqualTo("bob");
        assertThat(result.ownerAccountCreatedAt()).isEqualTo(CREATED);
        assertThat(result.auditPending()).isFalse();
        assertThat(after.getSpec().grantGeneration()).isEqualTo(1);
        assertThat(after.getSpec().createdBy()).isEqualTo(before.getSpec().createdBy());
        assertThat(after.getSpec().createdAt()).isEqualTo(before.getSpec().createdAt());
        assertThat(after.getSpec().defaultActivityId()).isEqualTo(before.getSpec().defaultActivityId());
        assertThat(after.getSpec().callsign()).isEqualTo(before.getSpec().callsign());
        assertThat(after.getSpec().ready()).isFalse();
        assertThat(after.getSpec().blocked()).isTrue();
        assertThat(after.getCreationDigest()).isEqualTo(before.getCreationDigest());
        assertThat(after.getProfile()).isEqualTo(before.getProfile());
        assertThat(JsonUtils.objectToJson(instances.get("instance-b"))).isEqualTo(other);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.actor()).isEqualTo("admin");
            assertThat(event.action()).isEqualTo("CHANGE_OWNER");
            assertThat(event.changes()).contains(new AuditEvent.Change("grantGeneration", "0", "1"));
        });
    }

    @Test
    void targetIdentityAndRoleAreRecheckedBeforeSaving() {
        assertStatus(409, () -> service.changeOwner(admin, "instance-a",
            new GovernanceModels.OwnerChange(1L, "bob", CREATED.minusSeconds(1))).block());
        users.get("bob").getMetadata().setCreationTimestamp(null);
        assertThat(service.target(admin, "instance-a", "bob").block().eligible()).isFalse();
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
        users.get("bob").getMetadata().setCreationTimestamp(CREATED);
        users.get("bob").getSpec().setDisabled(true);
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
        users.get("bob").getSpec().setDisabled(false);
        actors.put("bob", new Actor("bob", false, false, true));
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
        assertThat(instances.get("instance-a").getSpec().grantGeneration()).isZero();
        assertThat(events).isEmpty();
    }

    @Test
    void missingAndDeletedTargetsAreRejected() {
        assertStatus(400, () -> service.target(admin, "instance-a", "missing").block());
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(1L, "missing")).block());
        users.get("bob").getMetadata().setDeletionTimestamp(CREATED);
        assertStatus(400, () -> service.target(admin, "instance-a", "bob").block());
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
    }

    @Test
    void staleAndInvalidVersionsCannotChangeOwner() {
        assertStatus(409, () -> service.changeOwner(admin, "instance-a", change(0L, "bob")).block());
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(null, "bob")).block());
        assertStatus(400, () -> service.changeOwner(admin, "instance-a", change(-1L, "bob")).block());
        assertThat(events).isEmpty();
    }

    @Test
    void sameIdentityIsNoOpWhileOldRequestCannotRepeatSuccession() {
        var result = service.changeOwner(admin, "instance-a", change(1L, "bob")).block();
        var noOp = service.changeOwner(admin, "instance-a", change(result.version(), "bob")).block();
        assertThat(noOp.version()).isEqualTo(result.version());
        assertThat(instances.get("instance-a").getSpec().grantGeneration()).isEqualTo(1);
        assertThat(events).hasSize(1);
        assertStatus(409, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
    }

    @Test
    void legacyOwnerMustBeExplicitlyBoundEvenIfUsernameMatches() {
        var instance = instances.get("instance-a");
        var spec = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(spec.callsign(), spec.ownerUsername(), spec.defaultActivityId(),
            spec.ready(), spec.blocked(), spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), null, 0));
        addUser("alice", true);
        assertThat(service.get(admin, "instance-a").block().ownerBindingRequired()).isTrue();
        assertThat(service.changeOwner(admin, "instance-a", change(1L, "alice")).block().ownerBindingRequired()).isFalse();
        assertThat(instances.get("instance-a").getSpec().grantGeneration()).isEqualTo(1);
    }

    @Test
    void failedAuditRetainsCommittedOwnerAndRetryOnlyCompletesOriginalEvent() {
        auditFails = true;
        assertStatus(503, () -> service.changeOwner(admin, "instance-a", change(1L, "bob")).block());
        var committed = instances.get("instance-a");
        assertThat(committed.getSpec().ownerUsername()).isEqualTo("bob");
        assertThat(committed.getSpec().grantGeneration()).isEqualTo(1);
        var pending = committed.getPendingAudit();
        assertThat(pending).isNotNull();
        assertStatus(409, () -> service.changeOwner(admin, "instance-a", change(2L, "bob")).block());
        auditFails = false;
        var result = service.retryAudit(admin, "instance-a").block();
        assertThat(result.auditPending()).isFalse();
        assertThat(events).containsExactly(pending);
        assertThat(instances.get("instance-a").getSpec().grantGeneration()).isEqualTo(1);
        service.retryAudit(admin, "instance-a").block();
        assertThat(events).containsExactly(pending);
    }

    @Test
    void blockAndUnblockPreserveOwnerGenerationAndDoNotRequireReady() {
        var before = copy(instances.get("instance-a"));
        var noOp = service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(1L, true)).block();
        assertThat(noOp.version()).isEqualTo(1L);
        assertThat(events).isEmpty();
        assertStatus(400, () -> service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(1L, null)).block());
        var unblocked = service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(1L, false)).block();
        assertThat(unblocked.blocked()).isFalse();
        assertThat(unblocked.ready()).isFalse();
        assertStatus(409, () -> service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(1L, true)).block());
        var blocked = service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(unblocked.version(), true)).block();
        assertThat(blocked.blocked()).isTrue();
        var spec = instances.get("instance-a").getSpec();
        assertThat(spec.ownerUsername()).isEqualTo(before.getSpec().ownerUsername());
        assertThat(spec.ownerAccountCreatedAt()).isEqualTo(before.getSpec().ownerAccountCreatedAt());
        assertThat(spec.grantGeneration()).isEqualTo(before.getSpec().grantGeneration());
        assertThat(spec.createdBy()).isEqualTo(before.getSpec().createdBy());
        assertThat(spec.createdAt()).isEqualTo(before.getSpec().createdAt());
        assertThat(instances.get("instance-a").getProfile()).isEqualTo(before.getProfile());
        assertThat(events).extracting(AuditEvent::action).containsExactly("UNBLOCK", "BLOCK");
    }

    @Test
    void blockAuditFailureRetainsStateAndPreventsNextMutationUntilRecovery() {
        auditFails = true;
        assertStatus(503, () -> service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(1L, false)).block());
        assertThat(instances.get("instance-a").getSpec().blocked()).isFalse();
        var pending = instances.get("instance-a").getPendingAudit();
        assertStatus(409, () -> service.setBlocked(admin, "instance-a", new GovernanceModels.BlockChange(2L, true)).block());
        auditFails = false;
        assertThat(service.retryAudit(admin, "instance-a").block().blocked()).isFalse();
        assertThat(events).containsExactly(pending);
    }

    private void addUser(String username, boolean callsignAdmin) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(username));
        user.getMetadata().setCreationTimestamp(CREATED);
        user.setSpec(new User.UserSpec());
        user.getSpec().setDisplayName(username);
        users.put(username, user);
        actors.put(username, new Actor(username, false, callsignAdmin, true));
    }

    private static GovernanceModels.OwnerChange change(Long version, String username) {
        return new GovernanceModels.OwnerChange(version, username, CREATED);
    }

    private static CallsignInstance copy(CallsignInstance value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CallsignInstance.class);
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).hasMessageContaining(Integer.toString(status));
    }
}
