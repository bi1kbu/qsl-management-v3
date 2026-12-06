package com.bi1kbu.qsl.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.ReferenceModels.AddressInput;
import com.bi1kbu.qsl.reference.ReferenceModels.CandidateInput;
import com.bi1kbu.qsl.reference.ReferenceModels.DefaultAddress;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileInput;
import com.bi1kbu.qsl.reference.ReferenceModels.ProfileView;
import com.bi1kbu.qsl.reference.ReferenceModels.State;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

class SharedProfileServiceTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ReferenceOperations operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
    private final AuditWriter writer = mock(AuditWriter.class);
    private final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
    private final AccessControl access = mock(AccessControl.class);
    private final EquipmentService equipment = mock(EquipmentService.class);
    private final ProfileClaimLifecycle lifecycle = mock(ProfileClaimLifecycle.class);
    private final SharedProfileService service = new SharedProfileService(client, operations, audit, access, equipment, lifecycle);
    private final Actor alice = new Actor("alice", false, false, true);
    private final Actor bob = new Actor("bob", false, false, true);
    private final Map<String, SharedProfile> records = new HashMap<>();
    private final Map<String, AuditEvent> events = new LinkedHashMap<>();

    @BeforeEach
    void storage() {
        operations.indexesReady();
        when(lifecycle.claimedProfiles(any())).thenReturn(Mono.just(java.util.Set.of()));
        when(access.actorFor(anyString())).thenAnswer(call -> Mono.just(
            new Actor(call.getArgument(0), false, false, true)));
        when(client.fetch(eq(SharedProfile.class), anyString())).thenAnswer(call ->
            Mono.fromSupplier(() -> copy(records.get(call.getArgument(1)))));
        when(client.listAll(eq(SharedProfile.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> {
                ListOptions query = call.getArgument(1);
                for (String subject : List.of("BA1ABC", "BG2XYZ")) {
                    if (query.equals(ListOptions.builder().andQuery(equal("subject", subject)).build())) {
                        return Flux.fromStream(records.values().stream()
                            .filter(item -> item.getSpec().subject().equals(subject)).map(SharedProfileServiceTest::copy));
                    }
                }
                throw new AssertionError("Unsupported profile lookup: " + query);
            });
        when(client.create(any(SharedProfile.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), true)));
        when(client.update(any(SharedProfile.class))).thenAnswer(call ->
            Mono.fromSupplier(() -> persist(call.getArgument(0), false)));
        when(equipment.find(any(EquipmentModel.Category.class), anyString())).thenReturn(Mono.empty());
        successfulAudit();
    }

    @Test
    void emptyOrInvalidSubjectSuggestionInputDoesNotReadTheIndex() {
        assertThat(service.subjectSuggestions("  ", 8).block()).isEmpty();
        assertStatus(400, () -> service.subjectSuggestions("A".repeat(65), 8).block());
        assertStatus(400, () -> service.subjectSuggestions(null, 0).block());
        assertStatus(400, () -> service.subjectSuggestions("BI1", 21).block());
        verifyNoInteractions(client);
    }

    @Test
    void subjectSuggestionReadFailureIsPropagated() {
        var unavailable = new IllegalStateException("test index failure");
        var options = ListOptions.builder().andQuery(equal("deleted", "false"))
            .andQuery(equal("subject", "BI1")).build();
        doReturn(Flux.error(unavailable)).when(client).listAll(SharedProfile.class, options, Sort.by("subject"));

        assertThatThrownBy(() -> service.subjectSuggestions(" bi1 ", 8).block()).isSameAs(unavailable);
    }

    @Test
    void lookupUsesSubjectForKnownSuffixAndKeepsStoredProfileIdentity() {
        var saved = service.create(alice, profileInput("BA1ABC", null, "operator@example.test")).block();
        assertThat(service.lookup(alice, " ba1abc/mm ").block().id()).isEqualTo(saved.id());
        assertThat(service.lookup(alice, "BA1ABC").block().subject()).isEqualTo("BA1ABC");
        assertStatus(400, () -> service.lookup(alice, "EA8/BA1ABC/P").block());
    }

    @Test
    void creationIsIdempotentAndReplayReturnsCurrentWithoutReapplyingOldContent() {
        var input = profileInput(" ba1abc ", "原始说明", "operator@example.test");
        var saved = service.create(alice, input).block();
        assertThat(saved.subject()).isEqualTo("BA1ABC");
        assertThat(service.create(alice, input).block()).isEqualTo(saved);
        var changed = service.edit(bob, saved.id(), new ProfileInput(null, saved.version(), null,
            "另一位操作员更正", null)).block();
        assertThat(changed.createdBy()).isEqualTo("alice");
        assertThat(changed.updatedBy()).isEqualTo("bob");
        assertThat(service.create(alice, input).block()).isEqualTo(changed);
        assertStatus(409, () -> service.create(alice, new ProfileInput(input.requestId(), null,
            "BA1ABC", "另一次内容", null)).block());
        assertThat(records).hasSize(1);
        assertThat(events.values()).extracting(AuditEvent::actor).containsExactly("alice", "bob");
        assertThat(events.values()).allSatisfy(event -> assertThat(event.callsignId()).isNull());
    }

    @Test
    void subjectIsUniqueAcrossSoftDeletedProfilesAndCannotBeChanged() {
        var saved = create();
        assertStatus(400, () -> service.edit(alice, saved.id(),
            new ProfileInput(null, saved.version(), "BG2XYZ", null, null)).block());
        var deleted = service.state(bob, saved.id(), new State(saved.version(), true)).block();
        assertStatus(409, () -> service.create(bob, profileInput("BA1ABC", null, null)).block());
        assertStatus(409, () -> service.edit(bob, saved.id(),
            new ProfileInput(null, deleted.version(), null, "更改", null)).block());
        var restored = service.state(alice, saved.id(), new State(deleted.version(), false)).block();
        assertThat(restored.id()).isEqualTo(saved.id());
        assertThat(restored.createdAt()).isEqualTo(saved.createdAt());
        assertThat(restored.deleted()).isFalse();
        assertThat(service.create(alice, profileInput("BG2XYZ", null, null)).block().subject()).isEqualTo("BG2XYZ");
    }

    @Test
    void followUpsExcludeProfilesWithEmailAndKeepMissingOrSoftDeletedProfilesActionable() {
        var addressProfile = create();
        addressProfile = service.address(alice, addressProfile.id(), null, new AddressInput(addressProfile.version(),
            "收件人", null, "地址", null, null, "address@example.test", null, null, null)).block();
        var contactProfile = service.create(alice, profileInput("BG2XYZ", null, "station@example.test")).block();
        var subjects = Set.of("BA1ABC", "BG2XYZ", "BI1ABC");
        doAnswer(call -> Flux.fromIterable(records.values())).when(client).listAll(SharedProfile.class,
            ListOptions.builder().andQuery(in("subject", subjects)).build(), Sort.by("subject"));

        assertThat(service.contactFollowUps(alice, subjects, null, 1, 20).block().items())
            .containsExactly(new ReferenceModels.ContactFollowUp("BI1ABC", null, false));

        service.addressState(alice, addressProfile.id(), addressProfile.addresses().getFirst().id(),
            new State(addressProfile.version(), true)).block();
        service.state(alice, contactProfile.id(), new State(contactProfile.version(), true)).block();

        var result = service.contactFollowUps(alice, subjects, null, 1, 2).block();
        assertThat(result.total()).isEqualTo(3);
        assertThat(result.items()).containsExactly(
            new ReferenceModels.ContactFollowUp("BA1ABC", addressProfile.id(), false),
            new ReferenceModels.ContactFollowUp("BG2XYZ", contactProfile.id(), true));
        assertThat(service.contactFollowUps(alice, subjects, null, 2, 2).block().items())
            .containsExactly(new ReferenceModels.ContactFollowUp("BI1ABC", null, false));
        var missingEmail = service.contactFollowUps(alice, subjects,
            ReferenceModels.ContactFollowUpStatus.MISSING_EMAIL, 1, 1).block();
        assertThat(missingEmail.total()).isEqualTo(1);
        assertThat(missingEmail.items()).containsExactly(new ReferenceModels.ContactFollowUp("BA1ABC", addressProfile.id(), false));
    }

    @Test
    void basicContactCreatesOrFillsOnlyEmailAndRechecksCurrentProfile() {
        var existing = service.create(alice, profileInput("BA1ABC", "原说明", null)).block();
        var updated = service.saveBasicContact(bob, existing.subject(), "first@example.test").block();
        assertThat(updated.status()).isEqualTo(ReferenceModels.BasicContactStatus.UPDATED);
        var current = service.get(alice, existing.id()).block();
        assertThat(current.note()).isEqualTo("原说明");
        assertThat(current.email()).isEqualTo("first@example.test");
        assertThat(service.saveBasicContact(alice, existing.subject(), "second@example.test").block())
            .isEqualTo(new ReferenceModels.BasicContactResult(
                ReferenceModels.BasicContactStatus.ALREADY_HAS_EMAIL, existing.id(), "first@example.test"));
        assertThat(service.get(alice, existing.id()).block().email()).isEqualTo("first@example.test");

        var created = service.saveBasicContact(alice, "BG2XYZ", "new@example.test").block();
        assertThat(created.status()).isEqualTo(ReferenceModels.BasicContactStatus.CREATED);
        var basic = service.get(alice, created.profileId()).block();
        assertThat(basic.email()).isEqualTo("new@example.test");
        assertThat(basic.addresses()).isEmpty();
        assertThat(basic.receivingMethod()).isNull();
        var deleted = service.state(alice, basic.id(), new State(basic.version(), true)).block();
        assertThat(service.saveBasicContact(alice, deleted.subject(), "second@example.test").block().status())
            .isEqualTo(ReferenceModels.BasicContactStatus.DELETED);
    }

    @Test
    void manualEquipmentCandidatesRequireApprovedModelsAndAliasesDeduplicateByModelIdentity() {
        var saved = create();
        assertStatus(400, () -> service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.RIG, "未整理设备", null)).block());
        var model = model("rig-1", "ICOM", "IC-7300", false);
        when(equipment.find(EquipmentModel.Category.RIG, "7300")).thenReturn(Mono.just(model));
        when(equipment.find(EquipmentModel.Category.RIG, "IC 7300")).thenReturn(Mono.just(model));
        var first = service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.RIG, "7300", "对方提供")).block();
        assertThat(first.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.value()).isEqualTo("ICOM IC-7300");
            assertThat(candidate.modelId()).isEqualTo("rig-1");
        });
        var same = service.candidate(bob, first.id(), null,
            new CandidateInput(first.version(), SharedProfile.Field.RIG, "IC 7300", null)).block();
        assertThat(same).isEqualTo(first);
        String candidateId = first.candidates().getFirst().id();
        var deleted = service.candidateState(bob, first.id(), candidateId, new State(first.version(), true)).block();
        assertStatus(409, () -> service.candidate(alice, first.id(), null,
            new CandidateInput(deleted.version(), SharedProfile.Field.RIG, "IC 7300", null)).block());
        when(client.fetch(EquipmentModel.class, "rig-1")).thenReturn(Mono.just(model));
        var restored = service.candidateState(alice, first.id(), candidateId, new State(deleted.version(), false)).block();
        assertThat(restored.candidates()).singleElement().satisfies(candidate -> {
            assertThat(candidate.id()).isEqualTo(candidateId);
            assertThat(candidate.createdAt()).isEqualTo(first.candidates().getFirst().createdAt());
            assertThat(candidate.deleted()).isFalse();
        });
    }

    @Test
    void deletedOfficialModelsCannotCreateOrRestoreUsedCandidates() {
        var saved = create();
        when(equipment.find(EquipmentModel.Category.RIG, "停用设备")).thenReturn(
            Mono.just(model("rig-1", null, "停用设备", true)));
        assertStatus(400, () -> service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.RIG, "停用设备", null)).block());
        when(equipment.find(EquipmentModel.Category.RIG, "有效设备")).thenReturn(
            Mono.just(model("rig-2", null, "有效设备", false)));
        var used = add(saved, SharedProfile.Field.RIG, "有效设备");
        String candidateId = used.candidates().getFirst().id();
        var deleted = service.candidateState(alice, used.id(), candidateId, new State(used.version(), true)).block();
        when(client.fetch(EquipmentModel.class, "rig-2")).thenReturn(
            Mono.just(model("rig-2", null, "有效设备", true)));
        assertStatus(400, () -> service.candidateState(bob, used.id(), candidateId,
            new State(deleted.version(), false)).block());
        assertThat(service.get(alice, used.id()).block()).isEqualTo(deleted);
    }

    @Test
    void scalarCandidatesDeduplicateWithinFieldAndPreserveOriginalHistoryOnExplicitRestore() {
        var saved = create();
        var first = add(saved, SharedProfile.Field.POWER, "0.00");
        assertThat(first.candidates().getFirst().value()).isEqualTo("0");
        assertThat(add(first, SharedProfile.Field.POWER, "0")).isEqualTo(first);
        var qth = add(first, SharedProfile.Field.QTH, "北京 海淀");
        assertThat(add(qth, SharedProfile.Field.QTH, "北京海淀")).isEqualTo(qth);
        var grid = add(qth, SharedProfile.Field.GRID, "OM89");
        assertThat(add(grid, SharedProfile.Field.GRID, "om89")).isEqualTo(grid);
        assertStatus(400, () -> add(grid, SharedProfile.Field.GRID, "ZZ99"));
        assertStatus(400, () -> add(grid, SharedProfile.Field.POWER, "-1"));
        String id = first.candidates().getFirst().id();
        var deleted = service.candidateState(alice, grid.id(), id, new State(grid.version(), true)).block();
        assertStatus(409, () -> add(deleted, SharedProfile.Field.POWER, "0.0"));
        var restored = service.candidateState(bob, deleted.id(), id, new State(deleted.version(), false)).block();
        assertThat(restored.candidates().getFirst().id()).isEqualTo(id);
        assertThat(restored.candidates().getFirst().createdBy()).isEqualTo("alice");
        assertThat(restored.candidates().getFirst().updatedBy()).isEqualTo("bob");
        assertThat(restored.candidates()).hasSize(3);
    }

    @Test
    void candidateEditsAndRestorationCannotIntroduceDuplicateValues() {
        var saved = add(add(create(), SharedProfile.Field.QTH, "北京"), SharedProfile.Field.QTH, "上海");
        String second = saved.candidates().get(1).id();
        assertStatus(409, () -> service.candidate(alice, saved.id(), second,
            new CandidateInput(saved.version(), null, "北 京", null)).block());
        var deleted = service.candidateState(alice, saved.id(), second, new State(saved.version(), true)).block();
        // Defensive coverage for old/imported duplicates: a restore must preserve the uniqueness rule.
        var record = records.get(saved.id());
        var before = record.getSpec();
        var duplicate = new SharedProfile.Candidate(second, SharedProfile.Field.QTH, "北 京", null, null,
            true, "alice", before.createdAt(), "alice", before.updatedAt());
        record.setSpec(new SharedProfile.Spec(before.subject(), before.note(), before.email(), before.deleted(),
            List.of(before.candidates().getFirst(), duplicate), before.addresses(), before.defaultAddressId(),
            before.createdBy(), before.createdAt(), before.updatedBy(), before.updatedAt()));
        assertStatus(409, () -> service.candidateState(bob, saved.id(), second, new State(deleted.version(), false)).block());
    }

    @Test
    void addressesAreWholeGroupsAndDeletingDefaultClearsItInTheSameAggregateWrite() {
        var saved = create();
        assertStatus(400, () -> service.address(alice, saved.id(), null, addressInput(saved.version(), "", "地址一")).block());
        assertStatus(400, () -> service.address(alice, saved.id(), null, addressInput(saved.version(), "甲", "")).block());
        var first = service.address(alice, saved.id(), null, addressInput(saved.version(), "甲", "地址一")).block();
        var second = service.address(bob, saved.id(), null, addressInput(first.version(), "乙", "地址二")).block();
        assertThat(second.defaultAddressId()).isNull();
        String firstId = second.addresses().getFirst().id();
        String secondId = second.addresses().get(1).id();
        var selected = service.defaultAddress(alice, saved.id(), new DefaultAddress(second.version(), firstId)).block();
        var switched = service.defaultAddress(bob, saved.id(), new DefaultAddress(selected.version(), secondId)).block();
        assertThat(switched.defaultAddressId()).isEqualTo(secondId);
        assertThat(switched.addresses()).hasSize(2);
        assertStatus(404, () -> service.defaultAddress(alice, saved.id(), new DefaultAddress(switched.version(), "foreign-address")).block());
        var deleted = service.addressState(bob, saved.id(), secondId, new State(switched.version(), true)).block();
        assertThat(deleted.defaultAddressId()).isNull();
        assertThat(deleted.addresses().get(1).deleted()).isTrue();
        assertStatus(400, () -> service.defaultAddress(alice, saved.id(), new DefaultAddress(deleted.version(), secondId)).block());
        var restored = service.addressState(alice, saved.id(), secondId, new State(deleted.version(), false)).block();
        assertThat(restored.defaultAddressId()).isNull();
        assertThat(restored.addresses().get(1).id()).isEqualTo(secondId);
        assertThat(restored.addresses().get(1).recipient()).isEqualTo("乙");
        assertThat(restored.addresses().get(1).verifiedAt()).isEqualTo(Instant.parse("2026-10-20T10:00:00Z"));
    }

    @Test
    void addressEditPreservesIdCreationAndOmittedOptionalFieldsRemainUnknown() {
        var first = create();
        var saved = service.address(alice, first.id(), null, addressInput(first.version(), "甲", "地址一")).block();
        var original = saved.addresses().getFirst();
        var edited = service.address(bob, first.id(), original.id(), addressInput(saved.version(), "乙", "中文新地址")).block();
        var address = edited.addresses().getFirst();
        assertThat(address.id()).isEqualTo(original.id());
        assertThat(address.createdAt()).isEqualTo(original.createdAt());
        assertThat(address.createdBy()).isEqualTo("alice");
        assertThat(address.updatedBy()).isEqualTo("bob");
        assertThat(address.address()).isEqualTo("中文新地址");
        assertThat(address.country()).isNull();
        assertThat(address.postalCode()).isNull();
        assertThat(address.phone()).isNull();
        assertThat(address.email()).isNull();
    }

    @Test
    void historicalMissingRecipientCanBeCompletedWithoutInventingCreationFactsOrRelaxingValidation() {
        var saved = create();
        var record = records.get(saved.id());
        var before = record.getSpec();
        var address = new SharedProfile.Address("historical-address", null, null, "原地址", null,
            null, null, "原备注", null, null, false, null, null, null, null);
        record.setSpec(new SharedProfile.Spec(before.subject(), null, null, false, List.of(), List.of(address),
            null, null, null, null, null));
        assertStatus(400, () -> service.address(bob, saved.id(), address.id(),
            addressInput(saved.version(), "", "原地址")).block());
        var corrected = service.address(bob, saved.id(), address.id(), new AddressInput(saved.version(),
            "已核对收件人", null, "原地址", null, null, null, "原备注", null, null)).block();
        var next = corrected.addresses().getFirst();
        assertThat(next.id()).isEqualTo(address.id());
        assertThat(next.recipient()).isEqualTo("已核对收件人");
        assertThat(next.instructions()).isEqualTo("原备注");
        assertThat(next.createdBy()).isNull();
        assertThat(next.createdAt()).isNull();
        assertThat(next.updatedBy()).isEqualTo("bob");
        assertThat(next.updatedAt()).isNotNull();
        assertThat(corrected.createdAt()).isNull();
        assertThat(corrected.defaultAddressId()).isNull();
    }

    @Test
    void historicalMissingAddressCanBeCompletedWhileNewAddressStillRequiresIt() {
        var saved = create();
        var record = records.get(saved.id());
        var before = record.getSpec();
        var address = new SharedProfile.Address("historical-address", "甲", null, null, null,
            null, null, null, null, null, false, null, null, null, null);
        record.setSpec(new SharedProfile.Spec(before.subject(), null, null, false, List.of(), List.of(address),
            null, null, null, null, null));
        assertStatus(400, () -> service.address(bob, saved.id(), address.id(),
            addressInput(saved.version(), "甲", "")).block());
        var corrected = service.address(bob, saved.id(), address.id(),
            addressInput(saved.version(), "甲", "已核对地址")).block();
        assertThat(corrected.addresses().getFirst().address()).isEqualTo("已核对地址");
        assertThat(corrected.addresses().getFirst().createdBy()).isNull();
        assertThat(corrected.addresses().getFirst().createdAt()).isNull();
    }

    @Test
    void allPublicOperationsRecheckCurrentOperatorStatusAndVersion() {
        var saved = create();
        var deferred = service.edit(alice, saved.id(), new ProfileInput(null, saved.version(), null, "尚未执行", null));
        when(access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, deferred::block);
        assertStatus(403, () -> service.get(alice, saved.id()).block());
        assertStatus(403, () -> service.list(alice, null, false, 1, 20, Sort.Direction.ASC).block());
        assertStatus(403, () -> service.retryAudit(alice, saved.id()).block());
        assertStatus(403, () -> service.candidate(alice, saved.id(), null,
            new CandidateInput(saved.version(), SharedProfile.Field.QTH, "北京", null)).block());
        assertStatus(409, () -> service.edit(bob, saved.id(), new ProfileInput(null, saved.version() - 1,
            null, "版本过时", null)).block());
        assertThat(service.get(bob, saved.id()).block()).isEqualTo(saved);
    }

    @Test
    void concurrentCreatesOfOneSubjectCannotCreateTwoProfiles() {
        var gate = Sinks.<Void>empty();
        when(client.create(any(SharedProfile.class))).thenAnswer(call -> {
            SharedProfile requested = call.getArgument(0);
            return gate.asMono().then(Mono.fromSupplier(() -> persist(requested, true)));
        });
        var first = service.create(alice, profileInput("BA1ABC", null, null)).toFuture();
        var second = service.create(bob, profileInput("BA1ABC", null, null)).toFuture();
        assertThat(first).isNotDone();
        assertThat(second).isNotDone();
        assertThat(records).isEmpty();
        gate.tryEmitEmpty();
        assertThat(first.join().createdBy()).isEqualTo("alice");
        assertThatThrownBy(second::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(409));
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void queuedActionRechecksRoleAfterEarlierOperationCompletes() {
        var gate = Sinks.<Void>empty();
        when(client.create(any(SharedProfile.class))).thenAnswer(call -> {
            SharedProfile requested = call.getArgument(0);
            return gate.asMono().then(Mono.fromSupplier(() -> persist(requested, true)));
        });
        var first = service.create(alice, profileInput("BA1ABC", null, null)).toFuture();
        var queued = service.create(bob, profileInput("BG2XYZ", null, null)).toFuture();
        assertThat(queued).isNotDone();
        when(access.actorFor("bob")).thenReturn(Mono.just(new Actor("bob", false, false, false)));
        gate.tryEmitEmpty();
        first.join();
        assertThatThrownBy(queued::join).hasCauseInstanceOf(ResponseStatusException.class)
            .satisfies(error -> assertThat(((ResponseStatusException) error.getCause()).getStatusCode().value()).isEqualTo(403));
        assertThat(records).hasSize(1);
        assertThat(events).hasSize(1);
    }

    @Test
    void storageCasConflictIsAnErrorAndDoesNotReportOrAuditAnUnwrittenCandidate() {
        var saved = create();
        when(client.update(any(SharedProfile.class))).thenReturn(
            Mono.error(new OptimisticLockingFailureException("concurrent storage update")));
        assertStatus(409, () -> add(saved, SharedProfile.Field.QTH, "北京"));
        assertThat(service.get(bob, saved.id()).block()).isEqualTo(saved);
        assertThat(records.get(saved.id()).getSpec().candidates()).isEmpty();
        assertThat(events).hasSize(1);
    }

    @Test
    void failedAuditLeavesPersistentTaskAndBlocksFurtherMutationUntilExplicitRecovery() {
        var input = profileInput("BA1ABC", "中文说明", null);
        when(writer.append(any(AuditEvent.class))).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.create(alice, input).block());
        String id = RequestIdentity.name("profile", "alice", input.requestId());
        var pending = service.get(bob, id).block();
        assertThat(pending.auditPending()).isTrue();
        var event = records.get(id).getPendingAudit();
        assertStatus(409, () -> service.edit(bob, id, new ProfileInput(null, pending.version(), null, "覆盖", null)).block());
        assertStatus(409, () -> service.state(bob, id, new State(pending.version(), true)).block());
        successfulAudit();
        var recovered = service.retryAudit(bob, id).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(recovered.updatedBy()).isEqualTo("alice");
        assertThat(recovered.createdAt()).isEqualTo(pending.createdAt());
        assertThat(events.values()).containsExactly(event);
        assertThat(service.create(alice, input).block()).isEqualTo(recovered);
    }

    private ProfileView create() { return service.create(alice, profileInput("BA1ABC", null, null)).block(); }

    private ProfileView add(ProfileView profile, SharedProfile.Field field, String value) {
        return service.candidate(alice, profile.id(), null, new CandidateInput(profile.version(), field, value, null)).block();
    }

    private static ProfileInput profileInput(String subject, String note, String email) {
        return new ProfileInput(UUID.randomUUID().toString(), null, subject, note, email);
    }

    private static AddressInput addressInput(Long version, String recipient, String address) {
        return new AddressInput(version, recipient, null, address, null, null, null, null, "对方提供",
            Instant.parse("2026-10-20T10:00:00Z"));
    }

    private static EquipmentModel model(String id, String brand, String name, boolean deleted) {
        Instant at = Instant.parse("2026-10-20T09:00:00Z");
        var model = new EquipmentModel();
        model.setMetadata(RequestIdentity.metadata(id));
        model.setSpec(new EquipmentModel.Spec(EquipmentModel.Category.RIG, brand, name, List.of(), null, null,
            deleted, EquipmentModel.Review.APPROVED, null, null, "alice", at, "alice", at));
        return model;
    }

    private void successfulAudit() {
        when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.fromRunnable(() -> {
            AuditEvent event = call.getArgument(0);
            var previous = events.putIfAbsent(event.id(), event);
            assertThat(previous == null || previous.equals(event)).isTrue();
        }));
    }

    private SharedProfile persist(SharedProfile value, boolean create) {
        var saved = copy(value);
        String id = saved.getMetadata().getName();
        if (create) { saved.getMetadata().setVersion(1L); }
        else {
            var previous = records.get(id);
            if (!previous.getMetadata().getVersion().equals(saved.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale storage version");
            }
            saved.getMetadata().setVersion(previous.getMetadata().getVersion() + 1);
        }
        records.put(id, copy(saved));
        return copy(saved);
    }

    private static SharedProfile copy(SharedProfile value) {
        if (value == null) { return null; }
        var copied = new SharedProfile();
        copied.setMetadata(RequestIdentity.metadata(value.getMetadata().getName()));
        copied.getMetadata().setVersion(value.getMetadata().getVersion());
        // Specs, their lists, and audit records are immutable; metadata is the mutable storage envelope.
        copied.setSpec(value.getSpec());
        copied.setCreationDigest(value.getCreationDigest());
        copied.setPendingAudit(value.getPendingAudit());
        return copied;
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
