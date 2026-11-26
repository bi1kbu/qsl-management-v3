package com.bi1kbu.qsl.reference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.invitation.InvitationRegistration;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class ProfileClaimFixture {
    static final Instant NOW = Instant.parse("2026-11-24T03:00:00Z");
    final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    final ReferenceOperations operations = new ReferenceOperations(new QslMaintenance());
    final AuditWriter writer = mock(AuditWriter.class);
    final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    final AccessControl access = mock(AccessControl.class);
    final SelfProfileAccounts accounts = new SelfProfileAccounts(client);
    final ProfileClaimLifecycle lifecycle = new ProfileClaimLifecycle(client, operations, writer,
        new com.bi1kbu.qsl.invitation.InvitationRevocation(client, operations, writer), access);
    final SharedProfileService profiles = new SharedProfileService(client, operations, audit, access, mock(EquipmentService.class), lifecycle);
    final SelfProfileSettingsService settings = new SelfProfileSettingsService(client, operations, accounts, access, writer);
    final ProfileClaimService claims = new ProfileClaimService(client, operations, accounts, access, audit, profiles, settings, lifecycle);
    final SelfProfileService self = new SelfProfileService(operations, claims, profiles, audit, new PublicBureauDirectory(client, operations));
    final Map<String, AbstractExtension> objects = new HashMap<>();
    final Map<String, AuditEvent> events = new LinkedHashMap<>();
    final Account alice = new Account("alice", NOW);
    final Account bob = new Account("bob", NOW);
    final Account manager = new Account("manager", NOW);
    final Account superuser = new Account("root", NOW);
    String failAuditAction;
    String failAuditResource;
    boolean failCreate;
    boolean managerRevoked;

    @SuppressWarnings({"unchecked", "rawtypes"})
    ProfileClaimFixture() {
        operations.indexesReady();
        for (Account account : List.of(alice, bob, manager, superuser)) {
            var user = new User(); user.setMetadata(RequestIdentity.metadata(account.username())); user.getMetadata().setCreationTimestamp(account.createdAt());
            user.setSpec(new User.UserSpec()); objects.put(account.username(), user);
        }
        when(access.actorFor(anyString())).thenAnswer(call -> {
            String name = call.getArgument(0);
            return Mono.just(new Actor(name, name.equals("root"), name.equals("root") || name.equals("manager") && !managerRevoked,
                name.equals("root") || name.equals("manager") && !managerRevoked));
        });
        when(client.fetch(any(Class.class), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            AbstractExtension value = objects.get(call.getArgument(1));
            return value != null && ((Class<?>) call.getArgument(0)).isInstance(value) ? copy(value) : null;
        }));
        when(client.create(any(AbstractExtension.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(AbstractExtension.class))).thenAnswer(call -> Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        when(client.countBy(org.mockito.ArgumentMatchers.eq(InvitationRegistration.class), any(ListOptions.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> {
                ListOptions options = call.getArgument(1);
                return objects.values().stream().filter(InvitationRegistration.class::isInstance)
                    .map(InvitationRegistration.class::cast).map(InvitationRegistration::reservedCallsign)
                    .filter(java.util.Objects::nonNull)
                    .filter(subject -> options.equals(ListOptions.builder().andQuery(equal("reservedCallsign", subject)).build()))
                    .count();
            }));
        when(client.listAll(any(Class.class), any(ListOptions.class), any(Sort.class))).thenAnswer(call -> Flux.defer(() -> {
            Class<?> type = call.getArgument(0); ListOptions options = call.getArgument(1);
            if (type == SharedProfile.class) {
                return Flux.fromIterable(objects.values().stream().filter(SharedProfile.class::isInstance).map(SharedProfile.class::cast)
                    .filter(profile -> options.equals(ListOptions.builder().andQuery(equal("subject", profile.getSpec().subject())).build()))
                    .map(ProfileClaimFixture::copy).toList());
            }
            if (type == com.bi1kbu.qsl.invitation.RegistrationInvitation.class) {
                return Flux.fromIterable(objects.values().stream().filter(type::isInstance)
                    .map(com.bi1kbu.qsl.invitation.RegistrationInvitation.class::cast)
                    .filter(value -> com.bi1kbu.qsl.invitation.InvitationQueryFixture.matches(options, value))
                    .map(ProfileClaimFixture::copy).toList());
            }
            return Flux.fromIterable(objects.values().stream().filter(type::isInstance).map(ProfileClaimFixture::copy).toList());
        }));
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
            AuditEvent event = call.getArgument(0);
            if (event.action().equals(failAuditAction) && (failAuditResource == null || event.resource().equals(failAuditResource))) {
                return Mono.error(new IllegalStateException("audit unavailable"));
            }
            events.putIfAbsent(event.id(), event); return Mono.empty();
        }));
        var configured = new SelfProfileSettings(); configured.setMetadata(RequestIdentity.metadata(SelfProfileSettings.NAME));
        configured.getMetadata().setVersion(1L); configured.setSpec(new SelfProfileSettings.Spec("review@example.test", "root", NOW));
        objects.put(SelfProfileSettings.NAME, configured);
    }
    AbstractExtension persist(AbstractExtension value, boolean create) {
        if (create && failCreate) { throw new IllegalStateException("unknown write result"); }
        var existing = objects.get(value.getMetadata().getName());
        if (create && existing != null) { throw new org.springframework.dao.DuplicateKeyException("duplicate"); }
        if (!create && existing != null && !java.util.Objects.equals(value.getMetadata().getVersion(), existing.getMetadata().getVersion())) {
            throw new org.springframework.dao.OptimisticLockingFailureException("stale");
        }
        value.getMetadata().setVersion(existing == null ? 1L : existing.getMetadata().getVersion() + 1);
        if (value.getMetadata().getCreationTimestamp() == null) { value.getMetadata().setCreationTimestamp(NOW); }
        objects.put(value.getMetadata().getName(), copy(value)); return value;
    }
    static AbstractExtension copy(AbstractExtension value) { return JsonUtils.jsonToObject(JsonUtils.objectToJson(value), value.getClass()); }
    SelfProfileModels.ClaimView apply(Account account, String subject) {
        return claims.apply(account, new SelfProfileModels.Apply(UUID.randomUUID().toString(), subject, "本人申请")).block();
    }
    SelfProfileModels.ReviewView approve(SelfProfileModels.ClaimView claim) {
        return claims.approve(manager, claim.claimId(), new SelfProfileModels.Decision(claim.version(), claim.businessRevision(), "邮件材料已核实")).block();
    }
    SharedProfile profile(String id, String subject, boolean deleted) {
        var value = profiles.newProfile(subject, id, "manager", NOW); value.getMetadata().setVersion(1L);
        value.setSpec(new SharedProfile.Spec(subject, "内部说明不得返回", "original@example.test", deleted, List.of(), List.of(), null, "manager", NOW, "manager", NOW));
        objects.put(id, copy(value)); return value;
    }
}
