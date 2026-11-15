package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.BackupJob;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.qso.Qso;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

class V2MigrationWriterTest {
    private static final Instant AT = Instant.parse("2026-11-13T00:00:00Z");
    private final MemoryHalo halo = new MemoryHalo();
    private final V2MigrationWriter writer = new V2MigrationWriter(halo.client);

    @Test
    void freezesOrderedTargetsAndCreatesIndependentCopiesWithDurableIntent() {
        var design = design("design");
        design.getMetadata().setVersion(72L);
        design.getMetadata().setCreationTimestamp(Instant.EPOCH);
        var qso = qso("qso");
        var plan = plan(design, qso);
        JsonNode before = JsonUtils.mapper().valueToTree(plan);
        var descriptor = writer.prepare("task", plan);
        var specs = halo.orderedItems().stream().map(V2MigrationItem::getSpec).toList();
        assertThat(halo.business).isEmpty();
        assertThat(descriptor).isEqualTo(JsonUtils.mapper().convertValue(descriptor,
            V2MigrationWriter.Descriptor.class));
        assertThat(specs).extracting(V2MigrationItem.Spec::ordinal).containsExactly(1, 2);
        assertThat(specs.getFirst().toString()).doesNotContain("private-original", "design", "task");
        assertThat(halo.orderedItems().getFirst().toString()).doesNotContain("private-original", "design", "task");
        halo.beforeCreate = value -> {
            if (!(value instanceof V2MigrationItem)) {
                assertThat(halo.itemFor(value.getMetadata().getName()).getState())
                    .isEqualTo(V2MigrationItem.State.WRITING);
            }
        };

        writer.execute(descriptor, () -> { });

        assertThat(halo.businessCreateOrder).containsExactly("CardDesign/design", "Qso/qso");
        assertThat(halo.orderedItems()).allSatisfy(item -> assertThat(item.getState())
            .isEqualTo(V2MigrationItem.State.WRITTEN));
        assertThat(halo.orderedItems().stream().map(V2MigrationItem::getSpec).toList()).isEqualTo(specs);
        assertThat(JsonUtils.mapper().<JsonNode>valueToTree(plan)).isEqualTo(before);
        assertThat(halo.business.get("Qso/qso").path("businessRevision").asText()).isEqualTo("qso-revision");
        assertThat(halo.business.get("CardDesign/design").path("metadata").has("annotations")).isFalse();
    }

    @Test
    void repeatsPreparationWithoutResettingWrittenItemsAndRejectsChangedPlan() {
        var plan = plan(design("one"), qso("two"));
        var descriptor = writer.prepare("task", plan);
        writer.execute(descriptor, () -> { });
        assertThat(new V2MigrationWriter(halo.client).prepare("task", plan)).isEqualTo(descriptor);
        assertThat(halo.itemCreates).isEqualTo(2);
        assertThat(halo.orderedItems()).allSatisfy(item -> assertThat(item.getState())
            .isEqualTo(V2MigrationItem.State.WRITTEN));

        assertThatThrownBy(() -> writer.prepare("task", plan(qso("two"), design("one"))))
            .hasMessageContaining("ITEM_MISSING_OR_CHANGED");
        assertThat(halo.businessCreates).isEqualTo(2);
    }

    @Test
    void reconstructsWriterAfterPartialPreparationWithUnknownItemCreateResult() {
        var fault = new IllegalStateException("lost response");
        halo.afterCreate = value -> {
            if (value instanceof V2MigrationItem item && item.getSpec().ordinal() == 2) { throw fault; }
        };
        var plan = plan(design("one"), qso("two"));
        assertThatThrownBy(() -> writer.prepare("task", plan)).isSameAs(fault);
        assertThat(halo.items).hasSize(2);
        assertThat(halo.business).isEmpty();

        halo.afterCreate = ignored -> { };
        var descriptor = new V2MigrationWriter(halo.client).prepare("task", plan);
        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.itemCreates).isEqualTo(2);
        assertThat(halo.businessCreates).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"changed-suffix", "added-suffix", "removed-suffix", "changed-instance"})
    void partialPreparationBindsUnwrittenSuffixBeforeAnotherItemCanBeAdded(String change) {
        var original = plan(design("one"), qso("two"));
        halo.afterCreate = value -> {
            if (value instanceof V2MigrationItem item && item.getSpec().ordinal() == 1) {
                throw new IllegalStateException("interrupted after prefix");
            }
        };
        assertThatThrownBy(() -> writer.prepare("task", original)).hasMessageContaining("interrupted after prefix");
        assertThat(halo.items).hasSize(1);
        halo.afterCreate = ignored -> { };
        var changed = switch (change) {
            case "changed-suffix" -> plan(design("one"), qso("other"));
            case "added-suffix" -> plan(design("one"), qso("two"), design("three"));
            case "removed-suffix" -> plan(design("one"));
            case "changed-instance" -> new V2MigrationTargets.Plan("other-instance", original.records());
            default -> throw new AssertionError();
        };

        assertThatThrownBy(() -> new V2MigrationWriter(halo.client).prepare("task", changed))
            .hasMessageContaining("ITEM_MANIFEST_BINDING_CHANGED");
        assertThat(halo.items).hasSize(1);
        assertThat(halo.itemCreates).isEqualTo(1);
        assertThat(halo.businessCreates).isZero();

        var descriptor = new V2MigrationWriter(halo.client).prepare("task", original);
        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.items).hasSize(2);
        assertThat(halo.businessCreates).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "extra", "ordinal", "json", "descriptor"})
    void validatesEntireManifestBeforeWritingAnyBusinessObject(String corruption) {
        var descriptor = writer.prepare("task", plan(design("one"), qso("two")));
        var last = halo.itemFor("two");
        var spec = last.getSpec();
        switch (corruption) {
            case "missing" -> halo.items.remove(last.getMetadata().getName());
            case "extra" -> {
                var extra = copy(last);
                extra.setMetadata(RequestIdentity.metadata("extra-item"));
                halo.items.put("extra-item", extra);
            }
            case "ordinal" -> last.setSpec(new V2MigrationItem.Spec(spec.taskId(), 1, spec.targetKind(),
                spec.targetName(), spec.expectedJson(), spec.sha256()));
            case "json" -> last.setSpec(new V2MigrationItem.Spec(spec.taskId(), spec.ordinal(), spec.targetKind(),
                spec.targetName(), spec.expectedJson().replace("qso-revision", "tampered-revision"), spec.sha256()));
            case "descriptor" -> descriptor = new V2MigrationWriter.Descriptor(descriptor.taskId(),
                "other-instance", descriptor.count(), descriptor.manifestHash());
            default -> throw new AssertionError();
        }
        var invalid = descriptor;
        assertThatThrownBy(() -> writer.execute(invalid, () -> { })).isInstanceOf(IllegalStateException.class);
        assertThat(halo.businessCreates).isZero();
        assertThat(halo.updates).isZero();
    }

    @Test
    void pendingNeverAdoptsEvenIdenticalExistingBusinessObject() {
        var target = design("one");
        var descriptor = writer.prepare("task", plan(target));
        halo.business.put("CardDesign/one", JsonUtils.mapper().valueToTree(target));

        assertThatThrownBy(() -> writer.execute(descriptor, () -> { }))
            .hasMessageContaining("PENDING_TARGET_ALREADY_EXISTS");
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.PENDING);
        assertThat(halo.businessCreates).isZero();
    }

    @Test
    void cancellationAfterIntentLeavesResumableWritingWithoutCreatingTarget() {
        var descriptor = writer.prepare("task", plan(design("one")));
        assertThatThrownBy(() -> writer.execute(descriptor, () -> {
            if (halo.itemFor("one").getState() == V2MigrationItem.State.WRITING) {
                throw new CancellationException("pause requested");
            }
        })).isInstanceOf(CancellationException.class);
        assertThat(halo.business).isEmpty();
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITING);

        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITTEN);
    }

    @Test
    void unknownBusinessCreateResultIsVerifiedAfterReconstructingWriterWithoutAnotherCreate() {
        var descriptor = writer.prepare("task", plan(design("one")));
        var fault = new IllegalStateException("lost response");
        halo.afterCreate = value -> {
            if (!(value instanceof V2MigrationItem)) { throw fault; }
        };
        assertThatThrownBy(() -> writer.execute(descriptor, () -> { })).isSameAs(fault);
        assertThat(halo.business).hasSize(1);
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITING);

        halo.afterCreate = ignored -> { };
        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITTEN);
    }

    @Test
    void failedCreateIsNotRetriedUntilExplicitResume() {
        var descriptor = writer.prepare("task", plan(design("one")));
        var fault = new IllegalStateException("write unavailable");
        halo.beforeCreate = value -> { if (!(value instanceof V2MigrationItem)) { throw fault; } };
        assertThatThrownBy(() -> writer.execute(descriptor, () -> { })).isSameAs(fault);
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.business).isEmpty();
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITING);

        halo.beforeCreate = ignored -> { };
        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.businessCreates).isEqualTo(2);
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITTEN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"WRITING", "WRITTEN"})
    void lostStateResponseCanResumeByVerifyingDurableStateAndTarget(String lostState) {
        var descriptor = writer.prepare("task", plan(design("one")));
        var fault = new IllegalStateException("lost state response");
        var state = V2MigrationItem.State.valueOf(lostState);
        halo.afterUpdate = item -> { if (item.getState() == state) { throw fault; } };
        assertThatThrownBy(() -> writer.execute(descriptor, () -> { })).isSameAs(fault);
        assertThat(halo.itemFor("one").getState()).isEqualTo(state);

        halo.afterUpdate = ignored -> { };
        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.updates).isEqualTo(2);
    }

    @Test
    void concurrentItemVersionChangeFailsWithoutCreatingOrRetrying() {
        var descriptor = writer.prepare("task", plan(design("one")));
        halo.beforeUpdate = input -> {
            var stored = halo.items.get(input.getMetadata().getName());
            stored.getMetadata().setVersion(stored.getMetadata().getVersion() + 1);
        };
        assertThatThrownBy(() -> writer.execute(descriptor, () -> { }))
            .isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(halo.updates).isEqualTo(1);
        assertThat(halo.businessCreates).isZero();
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.PENDING);
    }

    @Test
    void freshFetchDetectsStoredDifferenceEvenWhenCreateResponseMatchesExpected() {
        var descriptor = writer.prepare("task", plan(qso("one")));
        halo.afterCreate = value -> {
            if (!(value instanceof V2MigrationItem)) {
                halo.business.get("Qso/one").put("businessRevision", "changed-after-create");
            }
        };

        assertThatThrownBy(() -> writer.execute(descriptor, () -> { }))
            .hasMessageContaining("TARGET_CONTENT_CHANGED");
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITING);
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.updates).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown-field", "revision", "deleted", "annotation", "array-order", "original-text"})
    void writtenReadbackComparesEveryOtherFieldWithoutOverwritingDifferences(String change) {
        var descriptor = writer.prepare("task", plan(qso("one")));
        writer.execute(descriptor, () -> { });
        var raw = halo.business.get("Qso/one");
        switch (change) {
            case "unknown-field" -> raw.put("futureUnknownField", "retained by raw fetch");
            case "revision" -> raw.put("businessRevision", "new-revision");
            case "deleted" -> ((ObjectNode) raw.get("metadata")).put("deletionTimestamp", AT.toString());
            case "annotation" -> ((ObjectNode) raw.get("metadata")).putObject("annotations").put("another", "value");
            case "array-order" -> raw.putArray("importedSourceVersions").add("second").add("first");
            case "original-text" -> raw.put("activityName", "private-original");
            default -> throw new AssertionError();
        }
        var changed = raw.deepCopy();
        assertThatThrownBy(() -> new V2MigrationWriter(halo.client).execute(descriptor, () -> { }))
            .hasMessageContaining("TARGET_CONTENT_CHANGED");
        assertThat(halo.business.get("Qso/one")).isEqualTo(changed);
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.updates).isEqualTo(2);
    }

    @Test
    void writingNeverAdoptsDifferentContentOrUpdatesTheBusinessObject() {
        var descriptor = writer.prepare("task", plan(qso("one")));
        halo.itemFor("one").setState(V2MigrationItem.State.WRITING);
        var other = qso("one");
        other.setBusinessRevision("different");
        halo.business.put("Qso/one", JsonUtils.mapper().valueToTree(other));

        assertThatThrownBy(() -> writer.execute(descriptor, () -> { })).hasMessageContaining("TARGET_CONTENT_CHANGED");
        assertThat(halo.businessCreates).isZero();
        assertThat(halo.updates).isZero();
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITING);
    }

    @Test
    void writtenMissingTargetIsNeverRecreated() {
        var descriptor = writer.prepare("task", plan(design("one")));
        writer.execute(descriptor, () -> { });
        halo.business.clear();

        assertThatThrownBy(() -> new V2MigrationWriter(halo.client).execute(descriptor, () -> { }))
            .hasMessageContaining("TARGET_MISSING");
        assertThat(halo.business).isEmpty();
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.itemFor("one").getState()).isEqualTo(V2MigrationItem.State.WRITTEN);
    }

    @Test
    void finalVerificationDetectsEarlierTargetDisappearingDuringLaterWrite() {
        var descriptor = writer.prepare("task", plan(design("one"), qso("two")));
        halo.afterCreate = value -> {
            if (value instanceof Qso) { halo.business.remove("CardDesign/one"); }
        };
        assertThatThrownBy(() -> writer.execute(descriptor, () -> { })).hasMessageContaining("TARGET_MISSING");
        assertThat(halo.businessCreates).isEqualTo(2);
    }

    @Test
    void keyOrderAndPlatformMetadataChangesDoNotCreateFalseConflicts() {
        var first = qso("one");
        var labels = new LinkedHashMap<String, String>();
        labels.put("b", " B ");
        labels.put("a", " A ");
        first.getMetadata().setLabels(labels);
        var descriptor = writer.prepare("task", plan(first));
        var second = qso("one");
        var reordered = new LinkedHashMap<String, String>();
        reordered.put("a", " A ");
        reordered.put("b", " B ");
        second.getMetadata().setLabels(reordered);
        assertThat(writer.prepare("task", plan(second))).isEqualTo(descriptor);
        writer.execute(descriptor, () -> { });
        var stored = halo.business.get("Qso/one");
        var metadata = (ObjectNode) stored.get("metadata");
        metadata.put("version", 9876L);
        metadata.put("creationTimestamp", AT.plusSeconds(30).toString());
        var differentKeyOrder = JsonUtils.mapper().createObjectNode();
        var keys = new ArrayList<String>();
        stored.fieldNames().forEachRemaining(keys::add);
        keys.reversed().forEach(key -> differentKeyOrder.set(key, stored.get(key)));
        halo.business.put("Qso/one", differentKeyOrder);

        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.businessCreates).isEqualTo(1);
        assertThat(halo.updates).isEqualTo(2);
    }

    @Test
    void frozenExpectedContentIgnoresLaterChangesToOriginalPlanObject() {
        var original = qso("one");
        var descriptor = writer.prepare("task", plan(original));
        original.setBusinessRevision("later-edit");
        original.setActivityName("later name");
        original.getMetadata().setName("later-id");

        writer.execute(descriptor, () -> { });
        assertThat(halo.business).containsOnlyKeys("Qso/one");
        assertThat(halo.business.get("Qso/one").path("businessRevision").asText()).isEqualTo("qso-revision");
        assertThat(halo.business.get("Qso/one").path("activityName").asText()).isEqualTo(" private-original\n原文 ");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unchanged", "remove-expected-null", "add-extra-null"})
    void nativeReadbackPreservesAndChecksExplicitNullFields(String change) {
        var instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata("instance"));
        instance.setSpec(new CallsignInstance.Spec("BI1OWN", "admin", "activity", true, false,
            "admin", AT, "admin", AT, AT.minusSeconds(100), 0));
        instance.setProfile(CallsignProfile.empty());
        var descriptor = writer.prepare("task", plan(instance));
        writer.execute(descriptor, () -> { });
        var stored = halo.business.get("CallsignInstance/instance");
        assertThat(stored.path("profile").has("recipient")).isTrue();
        assertThat(stored.path("profile").path("recipient").isNull()).isTrue();
        if (change.equals("unchanged")) {
            new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
            assertThat(halo.businessCreates).isEqualTo(1);
        } else {
            if (change.equals("remove-expected-null")) { ((ObjectNode) stored.get("profile")).remove("recipient"); }
            else { stored.putNull("unexpectedNullField"); }
            assertThatThrownBy(() -> new V2MigrationWriter(halo.client).execute(descriptor, () -> { }))
                .hasMessageContaining("TARGET_CONTENT_CHANGED");
            assertThat(halo.businessCreates).isEqualTo(1);
        }
    }

    @Test
    void unsupportedBackupKindAndDuplicateTargetsFailBeforePersistingAnyItems() {
        var unsupported = new BackupJob();
        unsupported.setMetadata(RequestIdentity.metadata("backup"));
        assertThatThrownBy(() -> writer.prepare("task", plan(design("one"), unsupported)))
            .hasMessageContaining("UNSUPPORTED_TARGET_TYPE");
        assertThatThrownBy(() -> writer.prepare("task", plan(design("one"), design("one"))))
            .hasMessageContaining("DUPLICATE_TARGET");
        assertThat(halo.itemCreates).isZero();
    }

    @Test
    void interruptionBetweenItemsDoesNotRecreateAlreadyWrittenTarget() {
        var descriptor = writer.prepare("task", plan(design("one"), qso("two")));
        var stopped = new AtomicBoolean();
        assertThatThrownBy(() -> writer.execute(descriptor, () -> {
            if (halo.itemFor("one").getState() == V2MigrationItem.State.WRITTEN
                && stopped.compareAndSet(false, true)) {
                throw new CancellationException("pause between targets");
            }
        })).isInstanceOf(CancellationException.class);
        assertThat(halo.itemFor("two").getState()).isEqualTo(V2MigrationItem.State.PENDING);
        new V2MigrationWriter(halo.client).execute(descriptor, () -> { });
        assertThat(halo.businessCreateOrder).containsExactly("CardDesign/one", "Qso/two");
    }

    private static V2MigrationTargets.Plan plan(Extension... values) {
        return new V2MigrationTargets.Plan("instance", List.of(values));
    }

    private static CardDesign design(String id) {
        var value = new CardDesign();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setSpec(new CardDesign.Spec("instance", "private-original", new CardDesign.Usages(true, false, false),
            null, true, false, 1L, 3L, null, null, null, null));
        value.setBusinessRevision("design-revision");
        return value;
    }

    private static Qso qso(String id) {
        var value = new Qso();
        value.setMetadata(RequestIdentity.metadata(id));
        value.setBusinessRevision("qso-revision");
        value.setActivityName(" private-original\n原文 ");
        value.setImportedSourceVersions(List.of("first", "second"));
        return value;
    }

    private static V2MigrationItem copy(V2MigrationItem item) {
        return JsonUtils.mapper().convertValue(item, V2MigrationItem.class);
    }

    /** Models detached reads, Halo create mutation and optimistic metadata.version updates. */
    private static final class MemoryHalo {
        final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
        final Map<String, V2MigrationItem> items = new LinkedHashMap<>();
        final Map<String, ObjectNode> business = new LinkedHashMap<>();
        final List<String> businessCreateOrder = new ArrayList<>();
        Consumer<Extension> beforeCreate = ignored -> { };
        Consumer<Extension> afterCreate = ignored -> { };
        Consumer<V2MigrationItem> beforeUpdate = ignored -> { };
        Consumer<V2MigrationItem> afterUpdate = ignored -> { };
        int itemCreates;
        int businessCreates;
        int updates;

        MemoryHalo() {
            when(client.fetch(eq(V2MigrationItem.class), anyString())).thenAnswer(call -> Mono.defer(() -> {
                var item = items.get(call.getArgument(1, String.class));
                return Mono.justOrEmpty(item == null ? null : copy(item));
            }));
            when(client.listAll(eq(V2MigrationItem.class), any(), any())).thenAnswer(call -> Flux.defer(() ->
                Flux.fromIterable(items.values().stream().map(V2MigrationWriterTest::copy).toList())));
            when(client.fetch(any(GroupVersionKind.class), anyString())).thenAnswer(call -> Mono.defer(() -> {
                GroupVersionKind gvk = call.getArgument(0);
                var raw = business.get(gvk.kind() + "/" + call.getArgument(1));
                return Mono.justOrEmpty(raw == null ? null : new Unstructured(JsonUtils.mapper().convertValue(raw,
                    new TypeReference<Map<String, Object>>() { })));
            }));
            when(client.create(any(Extension.class))).thenAnswer(call -> Mono.defer(() -> {
                Extension input = call.getArgument(0);
                if (input instanceof V2MigrationItem) { itemCreates++; } else { businessCreates++; }
                beforeCreate.accept(input);
                // Official Halo create changes the submitted object's platform metadata.
                input.getMetadata().setCreationTimestamp(AT);
                input.getMetadata().setVersion(1L);
                if (input instanceof V2MigrationItem item) {
                    if (items.putIfAbsent(item.getMetadata().getName(), copy(item)) != null) {
                        return Mono.error(new IllegalStateException("duplicate item"));
                    }
                } else {
                    String key = input.getKind() + "/" + input.getMetadata().getName();
                    if (business.putIfAbsent(key, JsonUtils.mapper().valueToTree(input)) != null) {
                        return Mono.error(new IllegalStateException("duplicate business target"));
                    }
                    businessCreateOrder.add(key);
                }
                afterCreate.accept(input);
                return Mono.just(input);
            }));
            when(client.update(any(Extension.class))).thenAnswer(call -> Mono.defer(() -> {
                Extension value = call.getArgument(0);
                if (!(value instanceof V2MigrationItem input)) {
                    return Mono.error(new AssertionError("Business objects must never be updated"));
                }
                updates++;
                beforeUpdate.accept(input);
                var stored = items.get(input.getMetadata().getName());
                if (stored == null || !stored.getMetadata().getVersion().equals(input.getMetadata().getVersion())) {
                    return Mono.error(new OptimisticLockingFailureException("concurrent metadata version"));
                }
                input.getMetadata().setVersion(input.getMetadata().getVersion() + 1);
                items.put(input.getMetadata().getName(), copy(input));
                afterUpdate.accept(input);
                return Mono.just(input);
            }));
        }

        V2MigrationItem itemFor(String targetName) {
            return items.values().stream().filter(item -> item.getSpec().targetName().equals(targetName))
                .findFirst().orElseThrow();
        }

        List<V2MigrationItem> orderedItems() {
            return items.values().stream().sorted(Comparator.comparingInt(value -> value.getSpec().ordinal())).toList();
        }
    }
}
