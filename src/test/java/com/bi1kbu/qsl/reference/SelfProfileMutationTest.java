package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.reference.ReferenceModels.AddressInput;
import com.bi1kbu.qsl.reference.ReferenceModels.CandidateInput;
import com.bi1kbu.qsl.reference.ReferenceModels.DefaultAddress;
import com.bi1kbu.qsl.reference.ReferenceModels.State;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

class SelfProfileMutationTest {
    private static final Instant CREATED = Instant.parse("2026-10-20T01:00:00Z");
    private static final Instant VERIFIED = Instant.parse("2026-10-21T01:00:00Z");
    private static final String SELF = "registered-owner";
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ReferenceOperations operations = new ReferenceOperations(new QslMaintenance());
    private final AuditWriter writer = mock(AuditWriter.class);
    private final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    private final AccessControl access = mock(AccessControl.class);
    private final EquipmentService equipment = mock(EquipmentService.class);
    private final SharedProfileService service = new SharedProfileService(client, operations, audit, access, equipment, mock(ProfileClaimLifecycle.class));
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();
    private SharedProfile stored;

    @BeforeEach
    void setUp() {
        operations.indexesReady(); stored = initial();
        when(client.update(any(SharedProfile.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            SharedProfile incoming = call.getArgument(0);
            if (!stored.getMetadata().getVersion().equals(incoming.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            stored = copy(incoming); stored.getMetadata().setVersion(stored.getMetadata().getVersion() + 1);
            return copy(stored);
        }));
        when(client.create(any(SharedProfile.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            stored = copy(call.getArgument(0)); stored.getMetadata().setVersion(1L); return copy(stored);
        }));
        successfulAudit();
    }

    @Test
    void emailChangesWithinExistingGatePreserveInternalFieldsAndOriginalContributor() {
        var before = stored.getSpec();
        var changed = mutate(profile -> service.selfEmail(SELF, profile, version(profile), " owner@example.test "));
        assertThat(changed.getSpec().email()).isEqualTo("owner@example.test");
        assertThat(changed.getSpec().note()).isEqualTo(before.note());
        assertThat(changed.getSpec().candidates()).isEqualTo(before.candidates());
        assertThat(changed.getSpec().addresses()).isEqualTo(before.addresses());
        assertThat(changed.getSpec().createdBy()).isEqualTo("operator");
        assertThat(changed.getSpec().createdAt()).isEqualTo(CREATED);
        assertThat(changed.getSpec().updatedBy()).isEqualTo(SELF);
        assertThat(events.values()).extracting(AuditEvent::actor).containsExactly(SELF);
        var unchanged = mutate(profile -> service.selfEmail(SELF, profile, version(profile), "owner@example.test"));
        assertThat(version(unchanged)).isEqualTo(version(changed)); assertThat(events).hasSize(1);
        fails(400, () -> mutate(profile -> service.selfEmail(SELF, profile, version(profile), "bad mail@example.test")));
        assertThat(mutate(profile -> service.selfEmail(SELF, profile, version(profile), " ")).getSpec().email()).isNull();
        verifyNoInteractions(access, equipment);
    }

    @Test
    void qthAndGridUseExistingNormalizationDeduplicationAndPreserveExactPrivateSource() {
        var original = stored.getSpec().candidates().getFirst();
        var changed = mutate(profile -> service.selfCandidate(SELF, profile, "qth", new CandidateInput(version(profile),
            SharedProfile.Field.QTH, " 上海 ", "attacker replacement")));
        var candidate = changed.getSpec().candidates().getFirst();
        assertThat(candidate.value()).isEqualTo("上海"); assertThat(candidate.source()).isEqualTo(original.source());
        assertThat(candidate.createdBy()).isEqualTo("operator"); assertThat(candidate.createdAt()).isEqualTo(CREATED);
        assertThat(candidate.updatedBy()).isEqualTo(SELF);
        var repeated = mutate(profile -> service.selfCandidate(SELF, profile, null,
            new CandidateInput(version(profile), SharedProfile.Field.QTH, "上 海", "forged")));
        assertThat(version(repeated)).isEqualTo(version(changed));
        fails(400, () -> mutate(profile -> service.selfCandidate(SELF, profile, "grid",
            new CandidateInput(version(profile), SharedProfile.Field.GRID, "ZZ99", null))));
        fails(400, () -> mutate(profile -> service.selfCandidate(SELF, profile, null,
            new CandidateInput(version(profile), SharedProfile.Field.QTH, "x".repeat(501), null))));
        var added = mutate(profile -> service.selfCandidate(SELF, profile, null,
            new CandidateInput(version(profile), SharedProfile.Field.GRID, "om88aa", "forged")));
        assertThat(added.getSpec().candidates().getLast().source()).isNull();
        assertThat(added.getSpec().candidates().getLast().value()).isEqualTo("om88aa");
        verifyNoInteractions(access, equipment);
    }

    @ParameterizedTest
    @EnumSource(value = SharedProfile.Field.class, names = {"RIG", "ANTENNA", "FEEDLINE", "POWER"})
    void selfCannotAddEquipmentOrPowerCandidates(SharedProfile.Field field) {
        fails(400, () -> mutate(profile -> service.selfCandidate(SELF, profile, null,
            new CandidateInput(version(profile), field, "value", null))));
        assertThat(events).isEmpty(); verifyNoInteractions(equipment);
    }

    @Test
    void persistedFieldPreventsEditingOrDisablingRigThroughNullOrForgedField() {
        fails(400, () -> mutate(profile -> service.selfCandidate(SELF, profile, "rig",
            new CandidateInput(version(profile), null, "replacement", null))));
        fails(400, () -> mutate(profile -> service.selfCandidate(SELF, profile, "rig",
            new CandidateInput(version(profile), SharedProfile.Field.GRID, "OM88", null))));
        fails(400, () -> mutate(profile -> service.selfCandidateState(SELF, profile, "rig", new State(version(profile), true))));
        fails(404, () -> mutate(profile -> service.selfCandidateState(SELF, profile, "foreign", new State(version(profile), true))));
        assertThat(stored.getSpec().candidates()).isEqualTo(initial().getSpec().candidates());
        assertThat(events).isEmpty(); verifyNoInteractions(equipment);
    }

    @Test
    void disablingAndRestoringQthRetainsSourceAndDoesNotCreateDuplicateCandidate() {
        var original = stored.getSpec().candidates().getFirst();
        mutate(profile -> service.selfCandidateState(SELF, profile, "qth", new State(version(profile), true)));
        fails(409, () -> mutate(profile -> service.selfCandidate(SELF, profile, null,
            new CandidateInput(version(profile), SharedProfile.Field.QTH, "北 京", null))));
        var restored = mutate(profile -> service.selfCandidateState(SELF, profile, "qth", new State(version(profile), false)));
        var candidate = restored.getSpec().candidates().getFirst();
        assertThat(candidate.id()).isEqualTo(original.id()); assertThat(candidate.deleted()).isFalse();
        assertThat(candidate.source()).isEqualTo(original.source());
        assertThat(candidate.createdAt()).isEqualTo(original.createdAt());
        assertThat(restored.getSpec().candidates()).hasSize(3);
    }

    @Test
    void changingAddressBusinessContentClearsVerificationButPreservesInternalSourceAndIdentity() {
        var original = stored.getSpec().addresses().getFirst();
        var result = mutate(profile -> service.selfAddress(SELF, profile, "address", addressInput(version(profile), "新地址", "新寄送说明")));
        var changed = result.getSpec().addresses().getFirst();
        assertThat(changed.id()).isEqualTo(original.id()); assertThat(changed.createdBy()).isEqualTo(original.createdBy());
        assertThat(changed.createdAt()).isEqualTo(original.createdAt()); assertThat(changed.updatedBy()).isEqualTo(SELF);
        assertThat(changed.source()).isEqualTo(original.source()); assertThat(changed.verifiedAt()).isNull();
        assertThat(changed.addressLine2()).isEqualTo("新地址"); assertThat(changed.instructions()).isEqualTo("新寄送说明");
        assertThat(result.getSpec().note()).isEqualTo("后台内部备注");
        assertThat(result.getSpec().defaultAddressId()).isEqualTo("address");
    }

    @Test
    void normalizationOnlyAddressSaveIgnoresForgedSourceAndVerificationWithoutRewriting() {
        var before = stored.getSpec(); long version = version(stored);
        var result = mutate(profile -> service.selfAddress(SELF, profile, "address", addressInput(version(profile), " 旧地址 ", " 旧说明 ")));
        assertThat(result.getSpec()).isEqualTo(before); assertThat(version(result)).isEqualTo(version);
        assertThat(result.getSpec().addresses().getFirst().verifiedAt()).isEqualTo(VERIFIED);
        assertThat(events).isEmpty();
        var changed = mutate(profile -> service.selfAddress(SELF, profile, "address", addressInput(version(profile), "旧地址", "仅说明变化")));
        assertThat(changed.getSpec().addresses().getFirst().verifiedAt()).isNull();
    }

    @Test
    void newAddressCannotForgeSourceOrVerificationAndDoesNotChooseItselfAsDefault() {
        var result = mutate(profile -> service.selfAddress(SELF, profile, null, addressInput(version(profile), "新组地址", "新组说明")));
        var added = result.getSpec().addresses().getLast();
        assertThat(added.id()).isNotEqualTo("address"); assertThat(added.createdBy()).isEqualTo(SELF);
        assertThat(added.source()).isNull(); assertThat(added.verifiedAt()).isNull();
        assertThat(result.getSpec().defaultAddressId()).isEqualTo("address");
        fails(400, () -> mutate(profile -> service.selfAddress(SELF, profile, null, addressInput(version(profile), " ", null))));
        fails(400, () -> mutate(profile -> service.selfAddress(SELF, profile, null,
            new AddressInput(version(profile), "", null, null, "地址", null, null, null, null, null, null))));
        assertThat(stored.getSpec().addresses()).hasSize(2);
    }

    @Test
    void disablingDefaultAddressClearsDefaultAtomicallyAndRestoreRetainsVerification() {
        var disabled = mutate(profile -> service.selfAddressState(SELF, profile, "address", new State(version(profile), true)));
        assertThat(disabled.getSpec().defaultAddressId()).isNull();
        assertThat(disabled.getSpec().addresses().getFirst().verifiedAt()).isEqualTo(VERIFIED);
        fails(400, () -> mutate(profile -> service.selfDefaultAddress(SELF, profile, new DefaultAddress(version(profile), "address"))));
        fails(409, () -> mutate(profile -> service.selfAddress(SELF, profile, "address", addressInput(version(profile), "不能改", null))));
        var restored = mutate(profile -> service.selfAddressState(SELF, profile, "address", new State(version(profile), false)));
        assertThat(restored.getSpec().defaultAddressId()).isNull();
        assertThat(restored.getSpec().addresses().getFirst().source()).isEqualTo(" 内部地址来源 ");
        assertThat(restored.getSpec().addresses().getFirst().verifiedAt()).isEqualTo(VERIFIED);
        fails(404, () -> mutate(profile -> service.selfDefaultAddress(SELF, profile, new DefaultAddress(version(profile), "foreign"))));
        assertThat(mutate(profile -> service.selfDefaultAddress(SELF, profile, new DefaultAddress(version(profile), "address")))
            .getSpec().defaultAddressId()).isEqualTo("address");
    }

    @Test
    void versionAndAuditFailuresPreserveOneDurableChangeAndOriginalAuditActor() {
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        fails(503, () -> mutate(profile -> service.selfEmail(SELF, profile, version(profile), "new@example.test")));
        var pending = stored.getPendingAudit(); assertThat(pending).isNotNull();
        assertThat(stored.getSpec().email()).isEqualTo("new@example.test");
        fails(409, () -> mutate(profile -> service.selfEmail(SELF, profile, version(profile), "second@example.test")));
        successfulAudit();
        operations.run(() -> audit.finish(copy(stored))).block(Duration.ofSeconds(2));
        assertThat(events.values()).containsExactly(pending); assertThat(pending.actor()).isEqualTo(SELF);
        fails(409, () -> mutate(profile -> service.selfEmail(SELF, profile, 1L, "old-version@example.test")));
        assertThat(stored.getSpec().email()).isEqualTo("new@example.test");
        verifyNoInteractions(access);
    }

    @Test
    void failedCasDoesNotPersistOrAuditUnwrittenSelfChanges() {
        when(client.update(any(SharedProfile.class))).thenReturn(Mono.error(new OptimisticLockingFailureException("stale")));
        fails(409, () -> mutate(profile -> service.selfEmail(SELF, profile, version(profile), "new@example.test")));
        assertThat(stored.getSpec()).isEqualTo(initial().getSpec()); assertThat(events).isEmpty();
    }

    @Test
    void missingVersionAndSoftDeletedProfileCannotBeChangedThroughSelfHelpers() {
        fails(400, () -> mutate(profile -> service.selfEmail(SELF, profile, null, "new@example.test")));
        var before = stored.getSpec();
        stored.setSpec(new SharedProfile.Spec(before.subject(), before.note(), before.email(), true,
            before.candidates(), before.addresses(), before.defaultAddressId(), before.createdBy(), before.createdAt(),
            before.updatedBy(), before.updatedAt()));
        List<Function<SharedProfile, Mono<SharedProfile>>> mutations = List.of(
            profile -> service.selfEmail(SELF, profile, version(profile), "new@example.test"),
            profile -> service.selfCandidate(SELF, profile, "qth", new CandidateInput(version(profile),
                SharedProfile.Field.QTH, "新地点", null)),
            profile -> service.selfCandidateState(SELF, profile, "qth", new State(version(profile), true)),
            profile -> service.selfAddress(SELF, profile, "address", addressInput(version(profile), "新地址", null)),
            profile -> service.selfAddressState(SELF, profile, "address", new State(version(profile), true)),
            profile -> service.selfDefaultAddress(SELF, profile, new DefaultAddress(version(profile), null)));
        mutations.forEach(action -> fails(409, () -> mutate(action)));
        assertThat(stored.getSpec().email()).isEqualTo(before.email());
        assertThat(stored.getSpec().candidates()).isEqualTo(before.candidates());
        assertThat(stored.getSpec().addresses()).isEqualTo(before.addresses());
        assertThat(events).isEmpty();
    }

    @Test
    void approvedClaimCanCreateProfileThroughStringIdentityWithoutOperatorImpersonation() {
        var created = operations.run(() -> {
            var profile = service.newProfile("BB2BB", "approved-profile", SELF, CREATED);
            return service.save(profile, null, SELF, CREATED, "CREATE_FROM_CLAIM", "claim-command");
        }).block(Duration.ofSeconds(2));
        assertThat(created.getSpec().subject()).isEqualTo("BB2BB");
        assertThat(created.getSpec().createdBy()).isEqualTo(SELF); assertThat(created.getSpec().createdAt()).isEqualTo(CREATED);
        assertThat(created.getPendingAudit()).isNull(); verifyNoInteractions(access, equipment);
    }

    private SharedProfile mutate(Function<SharedProfile, Mono<SharedProfile>> action) {
        // The claim service already owns this gate. Reacquiring it in a helper would deadlock this test.
        return operations.run(() -> action.apply(copy(stored))).block(Duration.ofSeconds(2));
    }
    private static long version(SharedProfile profile) { return profile.getMetadata().getVersion(); }
    private static AddressInput addressInput(long version, String address, String instructions) {
        return new AddressInput(version, "本人", "中国", null, address, "100000", "12345", "old@example.test", instructions,
            "forged internal source", Instant.parse("2030-01-01T00:00:00Z"));
    }
    private void successfulAudit() {
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0); events.putIfAbsent(event.id(), event);
        }));
    }
    private static SharedProfile initial() {
        var value = new SharedProfile(); value.setMetadata(RequestIdentity.metadata("profile")); value.getMetadata().setVersion(1L);
        value.setSpec(new SharedProfile.Spec("AA1AA", "后台内部备注", "old@example.test", false,
            List.of(candidate("qth", SharedProfile.Field.QTH, "北京"), candidate("grid", SharedProfile.Field.GRID, "OM89"),
                candidate("rig", SharedProfile.Field.RIG, "IC-7300")),
            List.of(new SharedProfile.Address("address", "本人", "中国", null, "旧地址", "100000", "12345", "old@example.test", "旧说明",
                " 内部地址来源 ", VERIFIED, false, "operator", CREATED, "operator", CREATED)),
            "address", "operator", CREATED, "operator", CREATED));
        return value;
    }
    private static SharedProfile.Candidate candidate(String id, SharedProfile.Field field, String value) {
        return new SharedProfile.Candidate(id, field, value, null, " 内部候选来源 ", false, "operator", CREATED, "operator", CREATED);
    }
    private static SharedProfile copy(SharedProfile value) {
        var copied = new SharedProfile(); copied.setMetadata(RequestIdentity.metadata(value.getMetadata().getName()));
        copied.getMetadata().setVersion(value.getMetadata().getVersion()); copied.setSpec(value.getSpec());
        copied.setPendingAudit(value.getPendingAudit()); copied.setCreationDigest(value.getCreationDigest()); return copied;
    }
    private static void fails(int status, org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
