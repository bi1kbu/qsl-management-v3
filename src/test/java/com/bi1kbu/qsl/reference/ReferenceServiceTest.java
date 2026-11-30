package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.EquipmentModel.Category.ANTENNA;
import static com.bi1kbu.qsl.reference.EquipmentModel.Category.FEEDLINE;
import static com.bi1kbu.qsl.reference.EquipmentModel.Category.RIG;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.EquipmentModel.Category;
import com.bi1kbu.qsl.reference.ReferenceModels.EquipmentInput;
import com.bi1kbu.qsl.reference.ReferenceModels.EquipmentView;
import com.bi1kbu.qsl.reference.ReferenceModels.ModelInput;
import com.bi1kbu.qsl.reference.SharedProfile.Field;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

public class ReferenceServiceTest {
    public static final Instant AT = Instant.parse("2026-10-20T12:34:56Z");
    private final Memory store = new Memory();

    @Test
    void onlyCounterpartEquipmentBecomesUsedWhileMyEquipmentRemainsIndependent() {
        var myRig = store.model(RIG, "My radio");
        var rig = store.model(RIG, "Contact radio");
        var antenna = store.model(ANTENNA, "Contact antenna");
        var plan = store.references.prepare("qso-1:create", "BG4ABC", "alice", AT, List.of(
            new EquipmentInput(RIG, myRig.model(), false), new EquipmentInput(RIG, rig.model(), true),
            new EquipmentInput(ANTENNA, antenna.model(), true), new EquipmentInput(FEEDLINE, "Contact feed line", true)),
            Map.of(Field.POWER, "0", Field.QTH, "中文通联地点", Field.GRID, "PM01"), List.of()).block();
        var result = store.references.complete(plan).block();
        var profile = store.profile(result.profileId());
        assertThat(profile.getSpec().candidates()).extracting(SharedProfile.Candidate::modelId)
            .contains(rig.id(), antenna.id()).doesNotContain(myRig.id());
        assertThat(profile.getSpec().candidates()).extracting(SharedProfile.Candidate::value)
            .containsExactlyInAnyOrder("Contact radio", "Contact antenna", "0", "中文通联地点", "PM01");
        assertThat(store.models).hasSize(3);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void completingAnOlderPendingContributionSkipsFeedlinesAndProcessesTheOtherFacts() {
        var plan = new ReferenceContribution("old:create", "BG4ABC", "alice", AT,
            List.of(new ReferenceContribution.Equipment(FEEDLINE, "RG-58", null, true, false),
                new ReferenceContribution.Equipment(FEEDLINE, "RG-213", "old-feedline-id", true, false),
                new ReferenceContribution.Equipment(ANTENNA, "自制偶极天线", null, true, false)),
            Map.of(Field.QTH, "上海"));

        var result = store.references.complete(plan).block();

        assertThat(store.models.values()).singleElement().satisfies(model -> {
            assertThat(model.getSpec().originalName()).isEqualTo("自制偶极天线");
            assertThat(model.getSpec().category()).isEqualTo(ANTENNA);
        });
        assertThat(store.profile(result.profileId()).getSpec().candidates())
            .extracting(SharedProfile.Candidate::value).containsExactly("上海");
        assertThat(result.warnings()).singleElement().asString().contains("自制偶极天线");
    }

    @Test
    void adoptingUnknownNeverRetrofitsOldRetryOrEditButFutureNewLogCanAddFormalUsage() {
        var unknown = store.references.prepare("old:create", "BG4ABC", "alice", AT,
            List.of(new EquipmentInput(RIG, "自制设备原文", true)), Map.of(), List.of()).block();
        var original = store.references.complete(unknown).block();
        assertThat(store.profile(original.profileId()).getSpec().candidates()).isEmpty();
        var proposal = store.models.values().iterator().next();
        var adopted = store.equipment.adopt(store.bob, proposal.getMetadata().getName(),
            new ModelInput(null, proposal.getMetadata().getVersion(), RIG, null, "Portable rig", List.of(), null, "人工查验")).block();
        store.references.complete(unknown).block();
        assertThat(store.profile(original.profileId()).getSpec().candidates()).isEmpty();
        var edited = store.references.prepare("old:edit:3", "BG4ABC", "bob", AT.plusSeconds(10),
            List.of(new EquipmentInput(RIG, "自制设备原文", true)), Map.of(Field.QTH, "新地点"), unknown.equipment()).block();
        assertThat(edited.equipment().getFirst().modelId()).isNull();
        store.references.complete(edited).block();
        assertThat(store.profile(original.profileId()).getSpec().candidates()).extracting(SharedProfile.Candidate::field)
            .containsExactly(Field.QTH);
        var fresh = store.references.prepare("new:create", "BG4ABC", "alice", AT.plusSeconds(20),
            List.of(new EquipmentInput(RIG, "自制设备原文", true)), Map.of(), List.of()).block();
        assertThat(fresh.equipment().getFirst().modelId()).isEqualTo(adopted.id());
        store.references.complete(fresh).block();
        assertThat(store.profile(original.profileId()).getSpec().candidates()).filteredOn(item -> item.field() == Field.RIG)
            .singleElement().satisfies(item -> {
                assertThat(item.value()).isEqualTo("Portable rig");
                assertThat(item.createdAt()).isEqualTo(fresh.occurredAt());
            });
        assertThat(unknown.equipment().getFirst().modelId()).isNull();
    }

    @Test
    void changedSubjectSupplementsCorrectProfileAndLeavesOriginalCandidatesForManualCleanup() {
        var first = scalar("qso:create", "BG4ABC", Field.QTH, "原记录地点");
        var old = store.references.complete(first).block();
        var oldBefore = store.profile(old.profileId()).getSpec();
        var corrected = new ReferenceContribution("qso:edit:3", "BG5XYZ", "bob", AT.plusSeconds(5),
            List.of(), Map.of(Field.QTH, "正确记录地点"));
        var next = store.references.complete(corrected).block();
        assertThat(next.profileId()).isNotEqualTo(old.profileId());
        assertThat(store.profile(old.profileId()).getSpec()).isEqualTo(oldBefore);
        assertThat(store.profile(next.profileId()).getSpec().candidates()).singleElement()
            .satisfies(item -> assertThat(item.value()).isEqualTo("正确记录地点"));
    }

    @Test
    void repeatedContributionDoesNotDuplicateCandidatesVersionsOrAuditAndKeepsOriginalActorAndTime() {
        var plan = scalar("qso:create", "BG4ABC", Field.QTH, "原始中文地点");
        var first = store.references.complete(plan).block();
        var profile = store.profile(first.profileId());
        int auditCount = store.events.size();
        assertThat(store.references.complete(plan).block()).isEqualTo(first);
        assertThat(store.profile(first.profileId()).getMetadata().getVersion()).isEqualTo(profile.getMetadata().getVersion());
        assertThat(store.events).hasSize(auditCount);
        assertThat(profile.getSpec().candidates()).singleElement().satisfies(item -> {
            assertThat(item.createdBy()).isEqualTo("alice");
            assertThat(item.createdAt()).isEqualTo(AT);
        });
        assertThat(store.events.values()).allSatisfy(event -> {
            assertThat(event.actor()).isEqualTo("alice");
            assertThat(event.occurredAt()).isEqualTo(AT);
            assertThat(event.callsignId()).isNull();
        });
    }

    @Test
    void editedAutomaticCandidateAndANewLogWithOriginalValueHaveIndependentIds() {
        var result = store.references.complete(scalar("first:create", "BG4ABC", Field.QTH, "地点A")).block();
        var original = store.profiles.get(store.alice, result.profileId()).block();
        String editedId = original.candidates().getFirst().id();
        store.profiles.candidate(store.bob, original.id(), editedId,
            new ReferenceModels.CandidateInput(original.version(), null, "地点B", "人工更正")).block();
        store.references.complete(scalar("second:create", "BG4ABC", Field.QTH, "地点A")).block();
        var current = store.profiles.get(store.alice, original.id()).block();
        assertThat(current.candidates()).extracting(SharedProfile.Candidate::id).doesNotHaveDuplicates();
        assertThat(current.candidates()).extracting(SharedProfile.Candidate::value).containsExactly("地点B", "地点A");
        var deleted = store.profiles.candidateState(store.alice, original.id(), editedId,
            new ReferenceModels.State(current.version(), true)).block();
        assertThat(deleted.candidates().getFirst().deleted()).isTrue();
        assertThat(deleted.candidates().get(1).deleted()).isFalse();
        assertThat(deleted.candidates().get(1).value()).isEqualTo("地点A");
    }

    @Test
    void retryAfterManualCandidateCorrectionCanSupplementAgainWithoutReusingDifferentAuditContents() {
        var plan = scalar("same:create", "BG4ABC", Field.QTH, "地点A");
        var result = store.references.complete(plan).block();
        var original = store.profiles.get(store.alice, result.profileId()).block();
        store.profiles.candidate(store.bob, original.id(), original.candidates().getFirst().id(),
            new ReferenceModels.CandidateInput(original.version(), null, "地点B", "人工更正")).block();
        // The shared write succeeded but the private QSO acknowledgement may still be pending.
        // Restored Halo versions can collide with the first supplement's storage version.
        store.profileRecords.get(original.id()).getMetadata().setVersion(2L);
        store.failAudit = true;
        assertThatThrownBy(() -> store.references.complete(plan).block()).hasMessageContaining("503");
        var pending = store.profile(original.id()).getPendingAudit();
        assertThat(store.events).doesNotContainKey(pending.id());
        store.failAudit = false;
        store.references.complete(plan).block();
        var recovered = store.profiles.get(store.alice, original.id()).block();
        assertThat(recovered.auditPending()).isFalse();
        assertThat(store.events.get(pending.id())).isEqualTo(pending);
        assertThat(recovered.candidates()).extracting(SharedProfile.Candidate::id).doesNotHaveDuplicates();
        assertThat(recovered.candidates()).extracting(SharedProfile.Candidate::value).containsExactly("地点B", "地点A");
        int auditCount = store.events.size();
        store.references.complete(plan).block();
        assertThat(store.profiles.get(store.alice, original.id()).block()).isEqualTo(recovered);
        assertThat(store.events).hasSize(auditCount);
    }

    @Test
    void softDeletedModelsMatchedBeforeOrAfterPreparationNeverReviveOrBecomeUsage() {
        var model = store.model(RIG, "Formal radio");
        var frozen = store.references.prepare("first:create", "BG4ABC", "alice", AT,
            List.of(new EquipmentInput(RIG, model.model(), true)), Map.of(), List.of()).block();
        var deleted = store.equipment.state(store.bob, model.id(), new ReferenceModels.State(model.version(), true)).block();
        var first = store.references.complete(frozen).block();
        assertThat(first.warnings()).singleElement().asString().contains("型号已删除");
        assertThat(store.profile(first.profileId()).getSpec().candidates()).isEmpty();
        var later = store.references.prepare("second:create", "BG4ABC", "alice", AT,
            List.of(new EquipmentInput(RIG, model.model(), true)), Map.of(), List.of()).block();
        assertThat(later.equipment().getFirst().deletedMatch()).isTrue();
        store.references.complete(later).block();
        assertThat(store.equipment.get(store.alice, model.id()).block()).isEqualTo(deleted);
        assertThat(store.profile(first.profileId()).getSpec().candidates()).isEmpty();
        assertThat(store.models).hasSize(1);
    }

    @Test
    void deletedProfilesAndCandidatesRemainDeletedWhenAnotherLogRepeatsTheirValues() {
        var result = store.references.complete(scalar("first:create", "BG4ABC", Field.QTH, "地点甲")).block();
        var original = store.profiles.get(store.alice, result.profileId()).block();
        String candidateId = original.candidates().getFirst().id();
        var removed = store.profiles.candidateState(store.bob, original.id(), candidateId,
            new ReferenceModels.State(original.version(), true)).block();
        var repeated = store.references.complete(scalar("second:create", "BG4ABC", Field.QTH, "地点甲")).block();
        assertThat(repeated.warnings()).singleElement().asString().contains("未自动恢复");
        assertThat(store.profiles.get(store.alice, original.id()).block()).isEqualTo(removed);
        var deleted = store.profiles.state(store.bob, original.id(), new ReferenceModels.State(removed.version(), true)).block();
        var next = store.references.complete(scalar("third:create", "BG4ABC", Field.QTH, "地点乙")).block();
        assertThat(next.warnings()).singleElement().asString().contains("档案已删除");
        assertThat(store.profiles.get(store.alice, original.id()).block()).isEqualTo(deleted);
        assertThat(store.profileRecords).hasSize(1);
    }

    @Test
    void usedSuggestionWinsByModelIdentityEvenWhenTheFormalModelWasRenamed() {
        var model = store.model(RIG, "Former model");
        var plan = store.references.prepare("qso:create", "BG4ABC", "alice", AT,
            List.of(new EquipmentInput(RIG, model.model(), true)), Map.of(), List.of()).block();
        var completed = store.references.complete(plan).block();
        var candidate = store.profile(completed.profileId()).getSpec().candidates().getFirst();
        store.equipment.edit(store.bob, model.id(), new ModelInput(null, model.version(), RIG, null,
            "New model", List.of("Former model"), null, null)).block();
        var other = store.model(RIG, "Another model");
        var result = store.references.suggest(store.alice, "BG4ABC/P", null, Field.RIG, "", false).block();
        assertThat(result.subject()).isEqualTo("BG4ABC");
        assertThat(result.items()).containsExactly(
            new ReferenceModels.Suggestion(model.id(), "New model", "USED"),
            new ReferenceModels.Suggestion(other.id(), other.model(), "MODEL"));
        assertThat(store.profile(completed.profileId()).getSpec().candidates().getFirst()).isEqualTo(candidate);
        store.expectModelLookup(RIG, "New mod");
        var selected = store.references.suggest(store.alice, "BG4ABC/P", null, Field.RIG, "New mod", false).block();
        assertThat(selected.items()).containsExactly(new ReferenceModels.Suggestion(model.id(), "New model", "USED"));
        var next = store.references.prepare("new:create", "BG4ABC", "alice", AT.plusSeconds(1),
            List.of(new EquipmentInput(RIG, selected.items().getFirst().value(), true)), Map.of(), List.of()).block();
        assertThat(next.equipment().getFirst().modelId()).isEqualTo(model.id());
        assertThat(store.models).hasSize(2);
    }

    @Test
    void modelsOnlyLookupIgnoresAnIncompleteOrStaleCounterpartSubject() {
        var model = store.model(RIG, "Formal model");
        var result = store.references.suggest(store.alice, "F/BG4ABC/P", "WRONG", Field.RIG, "", true).block();
        assertThat(result.items()).containsExactly(new ReferenceModels.Suggestion(model.id(), model.model(), "MODEL"));
    }

    @Test
    void searchingChineseBrandAndModelReturnsABilingualLabelWithAnEnglishSelectionValue() {
        var brand = new EquipmentBrand();
        brand.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(EquipmentBrand.id("Icom")));
        brand.setSpec(new EquipmentBrand.Spec("Icom", "艾可慕"));
        when(store.client.fetch(eq(EquipmentBrand.class), eq(brand.getMetadata().getName()))).thenReturn(Mono.just(brand));
        when(store.client.listAll(eq(EquipmentBrand.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> {
                assertThat((ListOptions) call.getArgument(1)).isEqualTo(ListOptions.builder()
                    .andQuery(contains("search", "艾可慕")).build());
                return Flux.just(brand);
            });
        var model = store.equipment.create(store.alice, new ModelInput(UUID.randomUUID().toString(), null, RIG, "Icom", "IC-705",
            List.of("705"), null, null, "便携型")).block();
        store.expectModelLookup(RIG, "便携", java.util.Set.of("ICOM"));

        var suggestions = store.references.suggest(store.alice, null, null, Field.RIG, "便携", true, "艾可慕").block();

        assertThat(suggestions.items()).containsExactly(new ReferenceModels.Suggestion(model.id(), "Icom IC-705",
            "MODEL", "Icom IC-705（艾可慕 便携型）"));
    }

    @Test
    void suggestionPermissionAndQueryFailuresRemainErrorsInsteadOfEmptyResults() {
        when(store.access.actorFor("alice")).thenReturn(Mono.just(new Actor("alice", false, false, false)));
        assertStatus(403, () -> store.references.suggest(store.alice, "BG4ABC", null, Field.RIG, "", false).block());
        when(store.access.actorFor("alice")).thenReturn(Mono.just(store.alice));
        when(store.client.listAll(eq(SharedProfile.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("profile query unavailable")));
        assertThatThrownBy(() -> store.references.suggest(store.alice, "BG4ABC", null, Field.QTH, "", false).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("profile query unavailable");
        when(store.client.listBy(eq(EquipmentModel.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("model query unavailable")));
        assertThatThrownBy(() -> store.references.suggest(store.alice, null, null, Field.RIG, "", true).block())
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("model query unavailable");
        assertThat(store.models).isEmpty();
        assertThat(store.profileRecords).isEmpty();
    }

    private static ReferenceContribution scalar(String id, String subject, Field field, String value) {
        return new ReferenceContribution(id, subject, "alice", AT, List.of(), Map.of(field, value));
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }

    /** In-memory Extension boundary shared by the QSO mapping tests; all business services are real. */
    public static final class Memory {
        public final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        public final AccessControl access = mock(AccessControl.class);
        public final AuditWriter writer = mock(AuditWriter.class);
        public final ReferenceOperations operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        public final ReferenceAudit audit = new ReferenceAudit(client, operations, writer);
        public final EquipmentService equipment = new EquipmentService(client, operations, audit, access);
        public final ProfileClaimLifecycle lifecycle = mock(ProfileClaimLifecycle.class);
        public final SharedProfileService profiles = new SharedProfileService(client, operations, audit, access, equipment, lifecycle);
        public final ReferenceService references = new ReferenceService(operations, equipment, profiles, audit);
        public final Actor alice = new Actor("alice", false, false, true);
        public final Actor bob = new Actor("bob", false, false, true);
        public final Map<String, EquipmentModel> models = new LinkedHashMap<>();
        public final Map<String, SharedProfile> profileRecords = new LinkedHashMap<>();
        public final Map<String, AuditEvent> events = new LinkedHashMap<>();
        public boolean failAudit;

        public Memory() {
            operations.indexesReady();
            when(lifecycle.claimedProfiles(any())).thenReturn(Mono.just(java.util.Set.of()));
            when(access.actorFor("alice")).thenReturn(Mono.just(alice));
            when(access.actorFor("bob")).thenReturn(Mono.just(bob));
            when(writer.append(any(AuditEvent.class))).thenAnswer(call -> Mono.defer(() -> {
                if (failAudit) { return Mono.error(new IllegalStateException("audit unavailable")); }
                AuditEvent event = call.getArgument(0);
                var before = events.putIfAbsent(event.id(), event);
                assertThat(before == null || before.equals(event)).isTrue();
                return Mono.empty();
            }));
            when(client.fetch(eq(EquipmentModel.class), anyString())).thenAnswer(call ->
                Mono.fromSupplier(() -> copy(models.get(call.getArgument(1)))));
            when(client.fetch(eq(SharedProfile.class), anyString())).thenAnswer(call ->
                Mono.fromSupplier(() -> copy(profileRecords.get(call.getArgument(1)))));
            when(client.create(any(EquipmentModel.class))).thenAnswer(call ->
                Mono.fromSupplier(() -> saveModel(call.getArgument(0), true)));
            when(client.update(any(EquipmentModel.class))).thenAnswer(call ->
                Mono.fromSupplier(() -> saveModel(call.getArgument(0), false)));
            when(client.create(any(SharedProfile.class))).thenAnswer(call ->
                Mono.fromSupplier(() -> saveProfile(call.getArgument(0), true)));
            when(client.update(any(SharedProfile.class))).thenAnswer(call ->
                Mono.fromSupplier(() -> saveProfile(call.getArgument(0), false)));
            when(client.listAll(eq(EquipmentModel.class), any(ListOptions.class), any(Sort.class)))
                .thenAnswer(call -> Flux.defer(() -> {
                    var query = ((ListOptions) call.getArgument(1)).getFieldSelector().query();
                    return Flux.fromStream(models.values().stream().filter(model -> {
                        var s = model.getSpec();
                        return EquipmentService.matchKeys(model).stream().anyMatch(key -> query.equals(equal("matchKeys", key)))
                            || s.originalName() != null && query.equals(equal("proposalKey",
                                s.category() + ":" + ReferenceText.key(s.originalName())));
                    }).map(Memory::copy));
                }));
            when(client.listAll(eq(SharedProfile.class), any(ListOptions.class), any(Sort.class)))
                .thenAnswer(call -> Flux.defer(() -> {
                    var query = ((ListOptions) call.getArgument(1)).getFieldSelector().query();
                    return Flux.fromStream(profileRecords.values().stream()
                        .filter(profile -> query.equals(equal("subject", profile.getSpec().subject()))).map(Memory::copy));
                }));
            expectModelLookup(RIG, "");
        }

        public void expectModelLookup(Category category, String query) {
            expectModelLookup(category, query, null);
        }

        public void expectModelLookup(Category category, String query, java.util.Set<String> brands) {
            when(client.listBy(eq(EquipmentModel.class), any(ListOptions.class), any(PageRequest.class)))
                .thenAnswer(call -> Mono.fromSupplier(() -> {
                    var expected = ListOptions.builder().andQuery(equal("review", "APPROVED"));
                    if (!query.isEmpty()) { expected.andQuery(contains("search", ReferenceText.key(query))); }
                    expected.andQuery(equal("deleted", "false")).andQuery(equal("category", category.name()));
                    if (brands != null) {
                        expected.andQuery(run.halo.app.extension.index.query.Queries.in("brand", brands));
                    }
                    assertThat((ListOptions) call.getArgument(1)).isEqualTo(expected.build());
                    var result = models.values().stream().filter(model -> {
                        var s = model.getSpec();
                        String search = s.name() + java.util.Objects.requireNonNullElse(s.chineseName(), "")
                            + String.join("", s.aliases());
                        return s.review() == EquipmentModel.Review.APPROVED && !s.deleted() && s.category() == category
                            && (brands == null || brands.contains(EquipmentService.brandKey(s.brand())))
                            && ReferenceText.key(search).contains(ReferenceText.key(query));
                    }).limit(20).map(Memory::copy).toList();
                    return new ListResult<>(1, 20, result.size(), result);
                }));
        }

        public EquipmentView model(Category category, String name) {
            return equipment.create(alice, new ModelInput(UUID.randomUUID().toString(), null, category,
                null, name, List.of(), null, null)).block();
        }

        public SharedProfile profile(String id) { return copy(profileRecords.get(id)); }

        private EquipmentModel saveModel(EquipmentModel value, boolean create) {
            var saved = copy(value);
            version(saved, models.get(saved.getMetadata().getName()), create);
            models.put(saved.getMetadata().getName(), copy(saved));
            return copy(saved);
        }

        private SharedProfile saveProfile(SharedProfile value, boolean create) {
            var saved = copy(value);
            version(saved, profileRecords.get(saved.getMetadata().getName()), create);
            profileRecords.put(saved.getMetadata().getName(), copy(saved));
            return copy(saved);
        }

        private static void version(AbstractExtension next, AbstractExtension before, boolean create) {
            if (create) {
                if (before != null) { throw new AssertionError("unexpected duplicate Extension create"); }
                next.getMetadata().setVersion(1L);
            } else {
                if (before == null || !before.getMetadata().getVersion().equals(next.getMetadata().getVersion())) {
                    throw new OptimisticLockingFailureException("stale storage version");
                }
                next.getMetadata().setVersion(before.getMetadata().getVersion() + 1);
            }
        }

        private static EquipmentModel copy(EquipmentModel source) {
            if (source == null) { return null; }
            var result = new EquipmentModel();
            metadata(source, result);
            result.setSpec(source.getSpec());
            result.setPendingAudit(source.getPendingAudit());
            result.setCreationDigest(source.getCreationDigest());
            return result;
        }

        private static SharedProfile copy(SharedProfile source) {
            if (source == null) { return null; }
            var result = new SharedProfile();
            metadata(source, result);
            result.setSpec(source.getSpec());
            result.setPendingAudit(source.getPendingAudit());
            result.setCreationDigest(source.getCreationDigest());
            return result;
        }

        private static void metadata(AbstractExtension source, AbstractExtension target) {
            target.setMetadata(RequestIdentity.metadata(source.getMetadata().getName()));
            target.getMetadata().setVersion(source.getMetadata().getVersion());
        }
    }
}
