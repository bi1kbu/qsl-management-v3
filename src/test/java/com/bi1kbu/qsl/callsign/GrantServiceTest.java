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
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class GrantServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl roles = mock(AccessControl.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final Map<String, CallsignGrant> grants = new HashMap<>();
    private final Map<String, User> users = new HashMap<>();
    private final Map<String, AuditEvent> events = new HashMap<>();
    private final Actor owner = new Actor("alice", false, true, true);
    private final Actor operator = new Actor("bob", false, false, true);
    private final Actor administrator = new Actor("administrator", true, true, true);
    private final CallsignInstance instance = new CallsignInstance();
    private CallsignService callsigns;
    private GrantService service;

    @BeforeEach
    void storage() {
        var operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        callsigns = new CallsignService(client, audit, operations, roles);
        service = new GrantService(client, callsigns, operations, roles, audit);
        instance.setMetadata(RequestIdentity.metadata("instance-a"));
        instance.getMetadata().setVersion(1L);
        Instant at = Instant.parse("2026-10-20T01:00:00Z");
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", "alice", "default-a", true, false,
            "alice", at, "alice", at, at, 0));
        var user = new User();
        user.setMetadata(RequestIdentity.metadata("bob"));
        user.getMetadata().setCreationTimestamp(at);
        user.setSpec(new User.UserSpec());
        user.getSpec().setDisplayName("Bob");
        users.put("bob", user);
        var ownerAccount = new User();
        ownerAccount.setMetadata(RequestIdentity.metadata("alice"));
        ownerAccount.getMetadata().setCreationTimestamp(at);
        ownerAccount.setSpec(new User.UserSpec());
        users.put("alice", ownerAccount);
        when(client.fetch(eq(CallsignInstance.class), anyString())).thenAnswer(call ->
            "instance-a".equals(call.getArgument(1)) ? Mono.just(instance) : Mono.empty());
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(users.get(call.getArgument(1))));
        when(client.fetch(eq(CallsignGrant.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(grants.get(call.getArgument(1)))));
        when(client.create(any(CallsignGrant.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0))));
        when(client.update(any(CallsignGrant.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0))));
        when(roles.actorFor("alice")).thenReturn(Mono.just(owner));
        when(roles.actorFor("administrator")).thenReturn(Mono.just(administrator));
        when(roles.actorFor("bob")).thenReturn(Mono.just(operator));
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            var existing = events.putIfAbsent(event.id(), event);
            assertThat(existing == null || existing.equals(event)).isTrue();
        }));
    }

    @Test
    void sharedReadAndNodeLevelsDoNotGrantOwnershipAuditOrOtherNodeWrites() {
        create(CallsignGrant.Level.READ, CallsignGrant.Level.MANAGE, CallsignGrant.Level.OPERATE);
        var permissions = callsigns.permissions(operator, instance).block();
        assertThat(permissions.p01Operate()).isFalse();
        assertThat(permissions.p02Operate()).isTrue();
        assertThat(permissions.p02Manage()).isTrue();
        assertThat(permissions.p03Operate()).isTrue();
        assertThat(permissions.p03Manage()).isFalse();
        assertThat(permissions.readAudit()).isFalse();
        assertThat(permissions.manageGrants()).isFalse();
        callsigns.requireAccessible(operator, "instance-a").block();
        callsigns.requireManagement(operator, "instance-a", PermissionNode.P02).block();
        status(403, () -> callsigns.requireOperation(operator, "instance-a", PermissionNode.P01).block());
        status(403, () -> callsigns.requireManagement(operator, "instance-a", PermissionNode.P03).block());
        status(403, () -> callsigns.requireAuditAccess(new Actor("bob", false, true, true), "instance-a").block());
        status(403, () -> callsigns.requireGrantManager(operator, "instance-a").block());
    }

    @Test
    void revocationTakesEffectBeforeAuditAndOldCreateReplayNeverReactivatesIt() {
        var input = command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        var created = service.create(owner, "instance-a", input).block();
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.revoke(owner, "instance-a", created.grantId(), new GrantModels.Revoke(created.version())).block());
        assertThat(grants.get(created.grantId()).getSpec().active()).isFalse();
        assertThat(grants.get(created.grantId()).getPendingAudit()).isNotNull();
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.empty());
        var replayed = service.create(owner, "instance-a", input).block();
        assertThat(replayed.active()).isFalse();
        assertThat(replayed.effective()).isFalse();
        assertThat(replayed.auditPending()).isFalse();
    }

    @Test
    void sameUsernameNewAccountDoesNotInheritGrantAndExplicitAdjustmentRebindsIt() {
        var grant = create(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        users.get("bob").getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T02:00:00Z"));
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        var restored = service.edit(owner, "instance-a", grant.grantId(), new GrantModels.Edit(grant.version(), true,
            grant.p01(), grant.p02(), grant.p03())).block();
        assertThat(restored.effective()).isTrue();
        callsigns.requireOperation(operator, "instance-a", PermissionNode.P03).block();
        assertThat(events.values()).anyMatch(event -> event.changes().stream()
            .anyMatch(change -> change.field().equals("accountCreatedAt")));
    }

    @Test
    void targetLookupAndGrantChangesRequireCurrentOwnerAndEligibleRealAccount() {
        status(403, () -> service.target(operator, "instance-a", "bob").block());
        status(400, () -> service.target(owner, "instance-a", "missing").block());
        when(roles.actorFor("bob")).thenReturn(Mono.just(new Actor("bob", false, false, false)));
        assertThat(service.target(owner, "instance-a", "bob").block().eligible()).isFalse();
        status(400, () -> create(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.READ));
        when(roles.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, true)));
        status(403, () -> callsigns.requireAccessible(owner, "instance-a").block());
    }

    @Test
    void staleVersionAndMissingLevelsCannotChangeCurrentConfiguration() {
        var grant = create(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        status(409, () -> service.edit(owner, "instance-a", grant.grantId(), new GrantModels.Edit(grant.version() - 1,
            true, grant.p01(), grant.p02(), CallsignGrant.Level.MANAGE)).block());
        status(400, () -> service.edit(owner, "instance-a", grant.grantId(), new GrantModels.Edit(grant.version(),
            true, null, grant.p02(), grant.p03())).block());
        assertThat(grants.get(grant.grantId()).getSpec().p03()).isEqualTo(CallsignGrant.Level.OPERATE);
    }

    @Test
    void grantFollowsCurrentQslGroupAndReauthorizationBindsTheNewGroup() {
        var grant = create(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        var manager = new Actor("bob", false, true, true);
        when(roles.actorFor("bob")).thenReturn(Mono.just(manager));
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        status(403, () -> callsigns.requireCardAccessible(operator, "instance-a").block());
        assertThat(service.retryAudit(owner, "instance-a", grant.grantId()).block().effective()).isFalse();

        when(roles.actorFor("bob")).thenReturn(Mono.just(operator));
        callsigns.requireCardContinuation(manager, "instance-a").block();
        assertThat(service.retryAudit(owner, "instance-a", grant.grantId()).block().effective()).isTrue();

        when(roles.actorFor("bob")).thenReturn(Mono.just(manager));
        var refreshed = service.edit(owner, "instance-a", grant.grantId(), new GrantModels.Edit(grant.version(),
            true, grant.p01(), grant.p02(), grant.p03())).block();
        assertThat(refreshed.effective()).isTrue();
        callsigns.requireOperation(manager, "instance-a", PermissionNode.P03).block();
        when(roles.actorFor("bob")).thenReturn(Mono.just(operator));
        status(403, () -> callsigns.requireAccessible(manager, "instance-a").block());
    }

    @Test
    void adjustmentsAndRevocationOnlyAffectTheSelectedCallsignWhenTheGroupReturns() {
        var second = new CallsignInstance();
        second.setMetadata(RequestIdentity.metadata("instance-b"));
        var first = instance.getSpec();
        second.setSpec(new CallsignInstance.Spec("BI1ABC", owner.username(), "default-b", true, false,
            owner.username(), first.createdAt(), owner.username(), first.createdAt(), first.ownerAccountCreatedAt(), 0));
        when(client.fetch(CallsignInstance.class, "instance-b")).thenReturn(Mono.just(second));
        var grant = create(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        service.create(owner, "instance-b",
            command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE)).block();

        var readOnly = service.edit(owner, "instance-a", grant.grantId(), new GrantModels.Edit(grant.version(),
            true, grant.p01(), grant.p02(), CallsignGrant.Level.READ)).block();
        callsigns.requireAccessible(operator, "instance-a").block();
        status(403, () -> callsigns.requireCardContinuation(operator, "instance-a").block());
        callsigns.requireCardContinuation(operator, "instance-b").block();

        service.revoke(owner, "instance-a", grant.grantId(), new GrantModels.Revoke(readOnly.version())).block();
        when(roles.actorFor("bob")).thenReturn(Mono.just(new Actor("bob", false, false, false)));
        status(403, () -> callsigns.requireAccessible(operator, "instance-b").block());
        when(roles.actorFor("bob")).thenReturn(Mono.just(operator));
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        callsigns.requireCardContinuation(operator, "instance-b").block();
    }

    @Test
    void aLegacyRevisionNeedsExplicitRenewalAndCannotBeUpgradedByReplayingCreation() {
        var input = command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        var grant = service.create(owner, "instance-a", input).block();
        var stored = grants.get(grant.grantId());
        var spec = stored.getSpec();
        stored.setSpec(new CallsignGrant.Spec(spec.callsignId(), spec.username(), spec.accountCreatedAt(),
            "legacy-role-revision", true, spec.p01(), spec.p02(), spec.p03(), spec.createdBy(), spec.createdAt(),
            spec.updatedBy(), spec.updatedAt(), spec.grantGeneration()));
        var replay = service.create(owner, "instance-a", input).block();
        assertThat(replay.active()).isTrue();
        assertThat(replay.effective()).isFalse();
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());

        var renewed = service.edit(owner, "instance-a", grant.grantId(), new GrantModels.Edit(grant.version(),
            true, grant.p01(), grant.p02(), grant.p03())).block();
        assertThat(renewed.effective()).isTrue();
        callsigns.requireOperation(operator, "instance-a", PermissionNode.P03).block();
        assertThat(events.values()).anyMatch(event -> event.action().equals("GRANT_ADJUST")
            && event.changes().stream().anyMatch(change -> change.field().equals("roleRevision")));
    }

    @Test
    void downgradedOwnerCanOnlyUseExplicitGrantAndRestoredRoleRestoresImplicitOwnership() {
        var account = new User();
        account.setMetadata(RequestIdentity.metadata("alice"));
        account.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T01:00:00Z"));
        account.setSpec(new User.UserSpec());
        users.put("alice", account);
        var downgraded = new Actor("alice", false, false, true);
        when(roles.actorFor("alice")).thenReturn(Mono.just(downgraded));
        // The request's old Actor must not preserve the role while waiting in the write queue.
        status(403, () -> callsigns.requireGrantManager(owner, "instance-a").block());
        status(403, () -> callsigns.create(owner, new com.bi1kbu.qsl.api.ApiModels.CreateInstance(
            UUID.randomUUID().toString(), "BG4ABC")).block());
        var admin = new Actor("administrator", true, true, true);
        when(roles.actorFor("administrator")).thenReturn(Mono.just(admin));
        service.create(admin, "instance-a", new GrantModels.Create(UUID.randomUUID().toString(), "alice",
            CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE, CallsignGrant.Level.READ)).block();
        callsigns.requireOperation(owner, "instance-a", PermissionNode.P02).block();
        status(403, () -> callsigns.requireOperation(owner, "instance-a", PermissionNode.P01).block());
        status(403, () -> callsigns.requireGrantManager(owner, "instance-a").block());
        status(403, () -> callsigns.requireAuditAccess(owner, "instance-a").block());
        when(roles.actorFor("alice")).thenReturn(Mono.just(owner));
        callsigns.requireGrantManager(downgraded, "instance-a").block();
        callsigns.requireAuditAccess(downgraded, "instance-a").block();
    }

    @Test
    void sharedInstanceListingUsesCurrentGrantEvenWhenCandidateIndexStillContainsRevokedEntry() {
        var grant = create(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.READ);
        var staleIndexedGrant = copy(grants.get(grant.grantId()));
        var activity = new Activity();
        activity.setMetadata(RequestIdentity.metadata("default-a"));
        activity.setSpec(new Activity.Spec("instance-a", "默认活动", true, "alice",
            instance.getSpec().createdAt(), "alice", instance.getSpec().createdAt()));
        when(client.fetch(eq(Activity.class), eq("default-a"))).thenReturn(Mono.just(activity));
        when(client.listAll(eq(CallsignInstance.class), any(ListOptions.class), any(Sort.class))).thenReturn(Flux.empty());
        when(client.listAll(eq(CallsignGrant.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(staleIndexedGrant));
        var shared = callsigns.list(operator).block();
        assertThat(shared.items()).hasSize(1);
        assertThat(shared.canCreate()).isFalse();
        assertThat(shared.canManageSiteGrants()).isFalse();
        assertThat(shared.items().getFirst().permissions().p03Operate()).isFalse();
        assertThat(shared.items().getFirst().permissions().viewDeletedCards()).isFalse();
        service.revoke(owner, "instance-a", grant.grantId(), new GrantModels.Revoke(grant.version())).block();
        assertThat(callsigns.list(operator).block().items()).isEmpty();
    }

    @Test
    void reassignmentRevokesOldGenerationAndCreateReplayOrAuditRetryCannotReviveIt() {
        var input = command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        var created = service.create(administrator, "instance-a", input).block();
        var original = grants.get(created.grantId()).getSpec();
        reassignInstance();
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        when(roles.actorFor("bob")).thenReturn(Mono.just(new Actor("bob", false, true, true)));
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        when(roles.actorFor("bob")).thenReturn(Mono.just(operator));
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
        var replayed = service.create(administrator, "instance-a", input).block();
        assertThat(replayed.active()).isTrue();
        assertThat(replayed.effective()).isFalse();
        assertThat(replayed.inactiveReason()).isEqualTo("实例已重新分配，原共享授权已撤销，须重新授权");
        var retried = service.retryAudit(administrator, "instance-a", created.grantId()).block();
        assertThat(retried.effective()).isFalse();
        assertThat(grants.get(created.grantId()).getSpec()).isEqualTo(original);
    }

    @Test
    void pendingAuditCompletionAfterReassignmentDoesNotRenewAuthorization() {
        var input = command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
        when(audit.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        status(503, () -> service.create(administrator, "instance-a", input).block());
        String id = CallsignGrant.name("instance-a", "bob");
        var pending = grants.get(id).getPendingAudit();
        assertThat(pending).isNotNull();
        reassignInstance();
        when(audit.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            events.put(event.id(), event);
        }));
        var result = service.retryAudit(administrator, "instance-a", id).block();
        assertThat(result.effective()).isFalse();
        assertThat(result.auditPending()).isFalse();
        assertThat(grants.get(id).getSpec().grantGeneration()).isZero();
        assertThat(events.get(pending.id())).isEqualTo(pending);
        status(403, () -> callsigns.requireAccessible(operator, "instance-a").block());
    }

    @Test
    void explicitReauthorizationBindsCurrentGenerationAndAuditsTheChange() {
        var created = service.create(administrator, "instance-a",
            command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE)).block();
        reassignInstance();
        var renewed = service.edit(administrator, "instance-a", created.grantId(),
            new GrantModels.Edit(created.version(), true, created.p01(), created.p02(), created.p03())).block();
        assertThat(renewed.effective()).isTrue();
        assertThat(grants.get(created.grantId()).getSpec().grantGeneration()).isEqualTo(1);
        callsigns.requireOperation(operator, "instance-a", PermissionNode.P03).block();
        assertThat(events.values()).anyMatch(event -> event.action().equals("GRANT_ADJUST")
            && event.changes().contains(new AuditEvent.Change("grantGeneration", "0", "1")));
    }

    @Test
    void revocationAndInactiveAdjustmentKeepOldGenerationWhileNewGrantsUseCurrentGeneration() {
        var created = service.create(administrator, "instance-a",
            command(CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE)).block();
        reassignInstance();
        var inactive = service.edit(administrator, "instance-a", created.grantId(),
            new GrantModels.Edit(created.version(), false, created.p01(), created.p02(), created.p03())).block();
        assertThat(inactive.effective()).isFalse();
        assertThat(grants.get(created.grantId()).getSpec().grantGeneration()).isZero();
        service.revoke(administrator, "instance-a", created.grantId(), new GrantModels.Revoke(inactive.version())).block();
        assertThat(grants.get(created.grantId()).getSpec().grantGeneration()).isZero();
        var renewed = service.edit(administrator, "instance-a", created.grantId(),
            new GrantModels.Edit(inactive.version(), true, created.p01(), created.p02(), created.p03())).block();
        reassignInstance();
        service.revoke(administrator, "instance-a", created.grantId(), new GrantModels.Revoke(renewed.version())).block();
        assertThat(grants.get(created.grantId()).getSpec().grantGeneration()).isEqualTo(1);
        var fresh = service.create(administrator, "instance-a", new GrantModels.Create(UUID.randomUUID().toString(),
            "alice", CallsignGrant.Level.READ, CallsignGrant.Level.READ, CallsignGrant.Level.READ)).block();
        assertThat(fresh.effective()).isTrue();
        assertThat(grants.get(fresh.grantId()).getSpec().grantGeneration()).isEqualTo(2);
        assertThat(events.values()).anyMatch(event -> event.action().equals("GRANT_CREATE")
            && event.changes().contains(new AuditEvent.Change("grantGeneration", null, "2")));
    }

    private void reassignInstance() {
        var spec = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(spec.callsign(), "charlie", spec.defaultActivityId(),
            spec.ready(), spec.blocked(), spec.createdBy(), spec.createdAt(), "administrator", Instant.now(),
            Instant.parse("2026-10-20T02:00:00Z"), spec.grantGeneration() + 1));
    }

    private GrantModels.GrantView create(CallsignGrant.Level p01, CallsignGrant.Level p02, CallsignGrant.Level p03) {
        return service.create(owner, "instance-a", command(p01, p02, p03)).block();
    }
    private GrantModels.Create command(CallsignGrant.Level p01, CallsignGrant.Level p02, CallsignGrant.Level p03) {
        return new GrantModels.Create(UUID.randomUUID().toString(), "bob", p01, p02, p03);
    }
    private CallsignGrant persist(CallsignGrant value) {
        var saved = copy(value);
        var previous = grants.get(saved.getMetadata().getName());
        saved.getMetadata().setVersion(previous == null ? 1 : previous.getMetadata().getVersion() + 1);
        grants.put(saved.getMetadata().getName(), copy(saved));
        return copy(saved);
    }
    private static CallsignGrant copy(CallsignGrant value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), CallsignGrant.class);
    }
    private static void status(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
