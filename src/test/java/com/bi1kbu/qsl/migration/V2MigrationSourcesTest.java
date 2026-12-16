package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GVK;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

class V2MigrationSourcesTest {
    private static final String TASK = "synthetic-task";
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final V2MigrationSources archives = new V2MigrationSources(client);
    // Serialized storage ensures readback cannot merely reuse the object supplied to create.
    private final Map<String, String> stored = new LinkedHashMap<>();
    private final List<Integer> writes = new ArrayList<>();

    @BeforeEach
    void setUpStorage() {
        when(client.listAll(eq(V2MigrationSourceRecord.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(call -> Flux.defer(() -> {
                var values = new ArrayList<>(stored.values());
                Collections.reverse(values);
                return Flux.fromIterable(values).map(V2MigrationSourcesTest::decode);
            }));
        when(client.fetch(eq(V2MigrationSourceRecord.class), any(String.class)))
            .thenAnswer(call -> Mono.defer(() -> Mono.justOrEmpty(stored.get(call.getArgument(1))).map(V2MigrationSourcesTest::decode)));
        when(client.create(any(V2MigrationSourceRecord.class))).thenAnswer(call -> Mono.defer(() -> {
            V2MigrationSourceRecord input = call.getArgument(0);
            writes.add(input.getSpec().ordinal());
            return Mono.just(save(input));
        }));
    }

    @Test
    void archivesAllFieldsSequentiallyAndReadsStableSourceOrderFromSerializedStorage() {
        var input = List.of(source("SystemSetting", "private-setting"), source("QsoRecord", "private-qso"),
            source("CardRecord", "private-card"));
        var before = JsonUtils.mapper().valueToTree(input.stream().map(Unstructured::getData).toList());
        var snapshot = V2SourceSnapshot.capture(input);

        var descriptor = archives.prepare(TASK, snapshot).block();
        var restored = archives.read(descriptor).block();

        assertThat(descriptor).isEqualTo(new V2MigrationSources.Descriptor(TASK, 3, snapshot.sha256()));
        assertThat(restored).isEqualTo(snapshot);
        assertThat(writes).containsExactly(0, 1, 2);
        assertThat(JsonUtils.mapper().valueToTree(input.stream().map(Unstructured::getData).toList()).toString())
            .isEqualTo(before.toString());
        assertThat(stored.keySet()).allSatisfy(name -> assertThat(name)
            .matches("v2-source-[a-f0-9]{64}-[0-9]{10}").doesNotContain(TASK, "private-setting", "private-qso", "private-card"));
        assertThat(stored.values()).allSatisfy(json -> {
            var value = decode(json);
            assertThat(value.getApiVersion()).isEqualTo("qsl-management-v3.bi1kbu.com/v1alpha1");
            assertThat(value.getKind()).isEqualTo("V2MigrationSourceRecord");
            assertThat(value.getMetadata().getAnnotations())
                .containsEntry(V2MigrationSources.SNAPSHOT_HASH, snapshot.sha256())
                .containsEntry(V2MigrationSources.SNAPSHOT_COUNT, "3");
            assertThat(value.getSpec().source().originalJson()).contains("synthetic-private-value", "unknownTopLevel");
        });
        verify(client, never()).update(any(Extension.class));
        verify(client, never()).delete(any(Extension.class));
    }

    @Test
    void identicalPrepareIsIdempotentAndDoesNotOverwriteHaloMetadata() {
        var snapshot = snapshot();
        var first = archives.prepare(TASK, snapshot).block();
        var before = new LinkedHashMap<>(stored);

        assertThat(archives.prepare(TASK, snapshot).block()).isEqualTo(first);

        assertThat(stored).isEqualTo(before);
        assertThat(writes).containsExactly(0, 1);
        verify(client, times(2)).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void reorderedObjectKeysResumeByCanonicalHashAndKeepTheFirstOriginalJson() {
        var original = source("QsoRecord", "one");
        var snapshot = V2SourceSnapshot.capture(List.of(original));
        var descriptor = archives.prepare(TASK, snapshot).block();
        var reordered = new LinkedHashMap<String, Object>();
        var keys = new ArrayList<String>();
        for (Object key : original.getData().keySet()) { keys.add(String.class.cast(key)); }
        Collections.reverse(keys);
        keys.forEach(key -> reordered.put(key, original.getData().get(key)));
        var alternative = V2SourceSnapshot.capture(List.of(new Unstructured(reordered)));
        assertThat(alternative.sha256()).isEqualTo(snapshot.sha256());
        assertThat(alternative.sources().getFirst().originalJson()).isNotEqualTo(snapshot.sources().getFirst().originalJson());
        var before = new LinkedHashMap<>(stored);

        assertThat(archives.prepare(TASK, alternative).block()).isEqualTo(descriptor);

        assertThat(stored).isEqualTo(before);
        assertThat(archives.read(descriptor).block()).isEqualTo(snapshot);
        verify(client, times(1)).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void interruptedPrepareContinuesOnlyMissingRowsWithTheSameSnapshot() {
        var snapshot = snapshot();
        var attempts = new AtomicInteger();
        when(client.create(any(V2MigrationSourceRecord.class))).thenAnswer(call -> Mono.defer(() -> {
            V2MigrationSourceRecord input = call.getArgument(0);
            if (attempts.incrementAndGet() == 2) { return Mono.error(new IllegalStateException("synthetic-private-value")); }
            writes.add(input.getSpec().ordinal());
            return Mono.just(save(input));
        }));

        assertCode(() -> archives.prepare(TASK, snapshot).block(), "ARCHIVE_WRITE_OUTCOME_UNKNOWN");
        assertThat(stored).hasSize(1);
        assertThat(attempts.get()).isEqualTo(2);

        var descriptor = archives.prepare(TASK, snapshot).block();

        assertThat(archives.read(descriptor).block()).isEqualTo(snapshot);
        assertThat(writes).containsExactly(0, 1);
        assertThat(attempts.get()).isEqualTo(3);
    }

    @Test
    void aLostWriteResponseIsRecoveredByExplicitPrepareWithoutAnotherCreate() {
        var snapshot = V2SourceSnapshot.capture(List.of(source("QsoRecord", "one")));
        when(client.create(any(V2MigrationSourceRecord.class))).thenAnswer(call -> Mono.defer(() -> {
            save(call.getArgument(0));
            return Mono.error(new IllegalStateException("synthetic-private-value"));
        }));

        assertCode(() -> archives.prepare(TASK, snapshot).block(), "ARCHIVE_WRITE_OUTCOME_UNKNOWN");
        assertThat(stored).hasSize(1);
        assertThat(archives.read(archives.prepare(TASK, snapshot).block()).block()).isEqualTo(snapshot);
        verify(client, times(1)).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void changedUnwrittenSuffixCannotJoinAnIdenticalSavedPrefix() {
        var snapshot = snapshot();
        var calls = new AtomicInteger();
        when(client.create(any(V2MigrationSourceRecord.class))).thenAnswer(call -> Mono.defer(() ->
            calls.incrementAndGet() == 1 ? Mono.just(save(call.getArgument(0))) : Mono.error(new IllegalStateException("stop"))));
        assertCode(() -> archives.prepare(TASK, snapshot).block(), "ARCHIVE_WRITE_OUTCOME_UNKNOWN");
        var changed = snapshot.sources().stream().map(V2SourceSnapshot.Source::read).toList();
        changed.getLast().getData().put("unwritten-change", "new value");
        var differentSnapshot = V2SourceSnapshot.capture(changed);
        assertThat(differentSnapshot.sources().getFirst()).isEqualTo(snapshot.sources().getFirst());
        var before = new LinkedHashMap<>(stored);

        assertCode(() -> archives.prepare(TASK, differentSnapshot).block(), "ARCHIVE_SNAPSHOT_MISMATCH");

        assertThat(stored).isEqualTo(before);
        assertThat(calls.get()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "array"})
    void metadataVersionAndArrayOrderChangesCannotResumeAnExistingArchive(String mutation) {
        var snapshot = snapshot();
        archives.prepare(TASK, snapshot).block();
        var values = snapshot.sources().stream().map(V2SourceSnapshot.Source::read).toList();
        if (mutation.equals("version")) {
            @SuppressWarnings("unchecked")
            var metadata = (Map<String, Object>) values.getFirst().getData().get("metadata");
            metadata.put("version", 43L);
        } else {
            values.getFirst().getData().put("status", Map.of("future", java.util.Arrays.asList("原值", null, true)));
        }
        assertCode(() -> archives.prepare(TASK, V2SourceSnapshot.capture(values)).block(), "ARCHIVE_SNAPSHOT_MISMATCH");
        verify(client, times(2)).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void sameIdWithDifferentSourceIsNeverOverwritten() {
        var snapshot = snapshot();
        archives.prepare(TASK, snapshot).block();
        var row = first();
        var changed = row.getSpec().source().read();
        changed.getData().put("changed", "synthetic-private-value");
        var source = V2SourceSnapshot.capture(List.of(changed)).sources().getFirst();
        row.setSpec(new V2MigrationSourceRecord.Spec(TASK, 0, source));
        replace(row);
        var before = new LinkedHashMap<>(stored);

        assertCode(() -> archives.prepare(TASK, snapshot).block(), "ARCHIVE_SOURCE_CONFLICT");

        assertThat(stored).isEqualTo(before);
        verify(client, times(2)).create(any(V2MigrationSourceRecord.class));
        verify(client, never()).update(any(Extension.class));
    }

    @Test
    void differentTasksUseSeparateStableIdentitiesAndReadOnlyTheirOwnRows() {
        var snapshot = snapshot();
        var first = archives.prepare(TASK, snapshot).block();
        var second = archives.prepare("other-task", snapshot).block();

        assertThat(stored).hasSize(4);
        assertThat(archives.read(first).block()).isEqualTo(snapshot);
        assertThat(archives.read(second).block()).isEqualTo(snapshot);
    }

    @Test
    void readRejectsMissingAndExtraRowsRatherThanGuessingTheSnapshot() {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        var name = stored.keySet().iterator().next();
        String saved = stored.remove(name);
        assertCode(() -> archives.read(descriptor).block(), "ARCHIVE_SOURCE_MISSING");
        stored.put(name, saved);
        var extra = decode(saved);
        extra.getMetadata().setName("unexpected-archive-row");
        replace(extra);
        assertCode(() -> archives.read(descriptor).block(), "ARCHIVE_SOURCE_EXTRA");
    }

    @Test
    void repeatedOrdinalDoesNotSubstituteForAMissingSourceEvenWhenTheCountMatches() {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        var repeated = first();
        when(client.listAll(eq(V2MigrationSourceRecord.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(repeated, repeated));
        assertCode(() -> archives.read(descriptor).block(), "ARCHIVE_ORDINAL_DUPLICATE");
    }

    @Test
    void validatesOrdinalOrderAndWholeHashAfterCheckingTheDescriptorMarkers() {
        var snapshot = snapshot();
        var descriptor = archives.prepare(TASK, snapshot).block();
        var rows = stored.values().stream().map(V2MigrationSourcesTest::decode)
            .sorted(java.util.Comparator.comparingInt(value -> value.getSpec().ordinal())).toList();
        rows.getFirst().setSpec(new V2MigrationSourceRecord.Spec(TASK, 0, snapshot.sources().getLast()));
        rows.getLast().setSpec(new V2MigrationSourceRecord.Spec(TASK, 1, snapshot.sources().getFirst()));
        rows.forEach(this::replace);
        assertCode(() -> archives.read(descriptor).block(), "SOURCE_ORDER_INVALID");

        rows.getLast().setSpec(new V2MigrationSourceRecord.Spec(TASK, 1, snapshot.sources().getLast()));
        var changed = snapshot.sources().getFirst().read();
        changed.getData().put("newField", "changed");
        rows.getFirst().setSpec(new V2MigrationSourceRecord.Spec(TASK, 0,
            V2SourceSnapshot.capture(List.of(changed)).sources().getFirst()));
        rows.forEach(this::replace);
        assertCode(() -> archives.read(descriptor).block(), "SNAPSHOT_HASH_MISMATCH");
    }

    @ParameterizedTest
    @ValueSource(strings = {"hash", "count", "missing-marker"})
    void recordMarkersMustMatchTheAuthoritativeDescriptor(String mutation) {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        var row = first();
        var annotations = row.getMetadata().getAnnotations();
        switch (mutation) {
            case "hash" -> annotations.put(V2MigrationSources.SNAPSHOT_HASH, "0".repeat(64));
            case "count" -> annotations.put(V2MigrationSources.SNAPSHOT_COUNT, "99");
            case "missing-marker" -> row.getMetadata().setAnnotations(null);
            default -> throw new AssertionError(mutation);
        }
        replace(row);
        assertCode(() -> archives.read(descriptor).block(), "ARCHIVE_SNAPSHOT_MISMATCH");
    }

    @Test
    void mismatchedDescriptorIsNotReplacedByStoredValues() {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        assertCode(() -> archives.read(new V2MigrationSources.Descriptor(TASK, descriptor.count(), "0".repeat(64))).block(),
            "ARCHIVE_SNAPSHOT_MISMATCH");
        assertCode(() -> archives.read(new V2MigrationSources.Descriptor(TASK, descriptor.count() + 1, descriptor.snapshotSha256())).block(),
            "ARCHIVE_SOURCE_MISSING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "ordinal", "deleted", "name", "missing-spec"})
    void damagedArchiveIdentityCannotBeHiddenByFilteringOrSorting(String mutation) {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        var row = first();
        String oldName = row.getMetadata().getName();
        String expectedCode;
        switch (mutation) {
            case "task" -> {
                row.setSpec(new V2MigrationSourceRecord.Spec("another-task", 0, row.getSpec().source()));
                expectedCode = "ARCHIVE_ORDINAL_INVALID";
            }
            case "ordinal" -> {
                row.setSpec(new V2MigrationSourceRecord.Spec(TASK, 9, row.getSpec().source()));
                expectedCode = "ARCHIVE_ORDINAL_INVALID";
            }
            case "deleted" -> {
                row.getMetadata().setDeletionTimestamp(Instant.parse("2026-11-13T00:00:00Z"));
                expectedCode = "ARCHIVE_IDENTITY_INVALID";
            }
            case "name" -> {
                row.getMetadata().setName("another-name");
                expectedCode = "ARCHIVE_IDENTITY_INVALID";
            }
            case "missing-spec" -> {
                row.setSpec(null);
                expectedCode = "ARCHIVE_SOURCE_INVALID";
            }
            default -> throw new AssertionError(mutation);
        }
        stored.remove(oldName);
        replace(row);
        assertCode(() -> archives.read(descriptor).block(), expectedCode);
    }

    @Test
    void successfulCreateResponseWithoutDurableReadbackIsNotReportedAsPrepared() {
        when(client.create(any(V2MigrationSourceRecord.class))).thenAnswer(call -> Mono.just(call.getArgument(0)));
        assertCode(() -> archives.prepare(TASK, snapshot()).block(), "ARCHIVE_READBACK_MISSING");
        verify(client, times(1)).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void emptyCreateResponseIsAnUnknownOutcomeNotSuccess() {
        when(client.create(any(V2MigrationSourceRecord.class))).thenReturn(Mono.empty());
        assertCode(() -> archives.prepare(TASK, snapshot()).block(), "ARCHIVE_WRITE_OUTCOME_UNKNOWN");
        verify(client, times(1)).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void emptySnapshotStillNeedsItsPersistedDescriptorAndValidHash() {
        var empty = V2SourceSnapshot.capture(List.of());
        var descriptor = archives.prepare(TASK, empty).block();
        assertThat(archives.read(descriptor).block()).isEqualTo(empty);
        assertCode(() -> archives.read(new V2MigrationSources.Descriptor(TASK, 0, "0".repeat(64))).block(),
            "SNAPSHOT_HASH_MISMATCH");
        verify(client, never()).create(any(V2MigrationSourceRecord.class));
    }

    @Test
    void oldLogsCannotEnterTheArchiveAndCorruptStoredLogDataCannotBeRead() {
        assertThatThrownBy(() -> archives.prepare(TASK,
            V2SourceSnapshot.capture(List.of(source("QslAuditLog", "old-log")))).block())
            .isInstanceOf(V2SourceSnapshot.InvalidSnapshot.class);
        verify(client, never()).create(any(V2MigrationSourceRecord.class));

        var descriptor = archives.prepare(TASK, snapshot()).block();
        var row = first();
        ObjectNode raw = JsonUtils.mapper().valueToTree(row);
        var archivedSource = (ObjectNode) raw.at("/spec/source");
        archivedSource.put("originalJson", row.getSpec().source().originalJson().replace("CardRecord", "QslAuditLog"));
        stored.put(row.getMetadata().getName(), raw.toString());
        assertCode(() -> archives.read(descriptor).block(), "ARCHIVE_READ_FAILED");
    }

    @Test
    void privateSourceValuesNeverAppearInDiagnosticStringsOrWrappedClientErrors() {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        var row = first();
        assertThat(row.toString()).isEqualTo("V2MigrationSourceRecord[private migration source]");
        assertThat(row.getSpec().toString()).isEqualTo("Spec[private migration source]");
        assertThat(descriptor.toString()).isEqualTo("Descriptor[private migration source archive]");
        assertThat(encode(row)).contains("synthetic-private-value");
        when(client.listAll(eq(V2MigrationSourceRecord.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(new IllegalStateException("synthetic-private-value")));
        assertThatThrownBy(() -> archives.read(descriptor).block())
            .isInstanceOfSatisfying(V2MigrationSources.InvalidArchive.class, error -> {
                assertThat(error.code()).isEqualTo("ARCHIVE_READ_FAILED");
                assertThat(error.getMessage()).doesNotContain("synthetic-private-value");
                assertThat(error.getCause()).isNull();
            });
    }

    @Test
    void knownValidationCodesAreNotReplacedByGenericStorageFailures() {
        var descriptor = archives.prepare(TASK, snapshot()).block();
        var known = catchThrowable(() -> new V2MigrationSources.Descriptor(TASK, -1, descriptor.snapshotSha256()));
        when(client.listAll(eq(V2MigrationSourceRecord.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.error(known));
        assertThatThrownBy(() -> archives.read(descriptor).block()).isSameAs(known);
    }

    @Test
    void modelGvkIsSeparateFromTheOldCatalogAndInputValidationRunsBeforeIo() {
        var gvk = V2MigrationSourceRecord.class.getAnnotation(GVK.class);
        assertThat(gvk.group()).isEqualTo("qsl-management-v3.bi1kbu.com");
        assertThat(gvk.kind()).isEqualTo("V2MigrationSourceRecord");
        assertThat(V2SourceCatalog.entries()).noneMatch(entry -> entry.kind().equals(gvk.kind()));
        assertCode(() -> archives.prepare(" ", snapshot()).block(), "TASK_ID_INVALID");
        assertCode(() -> archives.prepare(TASK, null).block(), "SNAPSHOT_REQUIRED");
        assertCode(() -> archives.read(null).block(), "DESCRIPTOR_REQUIRED");
        assertCode(() -> new V2MigrationSources.Descriptor(TASK, -1, "0".repeat(64)), "SOURCE_COUNT_INVALID");
        assertCode(() -> new V2MigrationSources.Descriptor(TASK, 0, "private-not-a-hash"), "SNAPSHOT_HASH_INVALID");
        verify(client, never()).listAll(eq(V2MigrationSourceRecord.class), any(ListOptions.class), any(Sort.class));
    }

    private V2MigrationSourceRecord save(V2MigrationSourceRecord input) {
        var copy = decode(encode(input));
        copy.getMetadata().setVersion(7L);
        copy.getMetadata().setCreationTimestamp(Instant.parse("2026-11-13T00:00:00Z"));
        replace(copy);
        return decode(stored.get(copy.getMetadata().getName()));
    }

    private void replace(V2MigrationSourceRecord record) {
        stored.put(record.getMetadata().getName(), encode(record));
    }

    private V2MigrationSourceRecord first() {
        return stored.values().stream().map(V2MigrationSourcesTest::decode)
            .min(java.util.Comparator.comparingInt(row -> row.getSpec().ordinal())).orElseThrow();
    }

    private static String encode(V2MigrationSourceRecord record) {
        try { return JsonUtils.mapper().writeValueAsString(record); }
        catch (Exception error) { throw new AssertionError("Synthetic archive serialization failed", error); }
    }

    private static V2MigrationSourceRecord decode(String json) {
        try { return JsonUtils.mapper().readValue(json, V2MigrationSourceRecord.class); }
        catch (Exception error) { throw new IllegalStateException("Synthetic archive read failed", error); }
    }

    private static V2SourceSnapshot.Snapshot snapshot() {
        return V2SourceSnapshot.capture(List.of(source("QsoRecord", "one"), source("CardRecord", "two")));
    }

    private static Unstructured source(String kind, String name) {
        var spec = new LinkedHashMap<String, Object>();
        spec.put("text", " 中文原文\r\n保留 ");
        spec.put("private", "synthetic-private-value");
        spec.put("unknown", null);
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", Map.of("name", name, "version", 42L, "annotations", Map.of("original", "保留")));
        data.put("spec", spec);
        data.put("status", Map.of("future", java.util.Arrays.asList(true, null, "原值")));
        data.put("unknownTopLevel", Map.of("keep", 7));
        return new Unstructured(data);
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(V2MigrationSources.InvalidArchive.class,
            error -> assertThat(error.code()).isEqualTo(code));
    }
}
