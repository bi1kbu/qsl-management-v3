package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Sequential, immutable source archival. The outer worker owns maintenance and persists the descriptor. */
public final class V2MigrationSources {
    static final String SNAPSHOT_HASH = "qsl-management/migration-source-sha256";
    static final String SNAPSHOT_COUNT = "qsl-management/migration-source-count";
    private final ReactiveExtensionClient client;

    public V2MigrationSources(ReactiveExtensionClient client) {
        this.client = Objects.requireNonNull(client);
    }

    /** This authoritative manifest belongs in the outer task, including for an empty snapshot. */
    public record Descriptor(String taskId, int count, String snapshotSha256) {
        public Descriptor {
            if (taskId == null || taskId.isBlank() || taskId.length() > 253 || !taskId.equals(taskId.strip())) {
                throw invalid("TASK_ID_INVALID");
            }
            if (count < 0) { throw invalid("SOURCE_COUNT_INVALID"); }
            if (snapshotSha256 == null || !snapshotSha256.matches("[a-f0-9]{64}")) {
                throw invalid("SNAPSHOT_HASH_INVALID");
            }
        }
        @Override public String toString() { return "Descriptor[private migration source archive]"; }
    }

    /**
     * Reuse the same snapshot after interruption. Existing rows are compared, never overwritten.
     * Every row binds the whole hash/count, so an unchanged prefix cannot admit a different suffix.
     * A failed write is not retried here; a later explicit prepare verifies any durable result first.
     */
    public Mono<Descriptor> prepare(String taskId, V2SourceSnapshot.Snapshot snapshot) {
        return Mono.defer(() -> {
            if (snapshot == null) { return Mono.error(invalid("SNAPSHOT_REQUIRED")); }
            var descriptor = new Descriptor(taskId, snapshot.sources().size(), snapshot.sha256());
            return rows(descriptor).doOnNext(existing -> validateExisting(existing, descriptor, snapshot))
                .thenMany(Flux.range(0, descriptor.count()).concatMap(ordinal ->
                    save(descriptor, ordinal, snapshot.sources().get(ordinal)), 1))
                .then(read(descriptor))
                .thenReturn(descriptor);
        });
    }

    /** Never infers a manifest from whichever rows survived; missing, extra or changed rows fail. */
    public Mono<V2SourceSnapshot.Snapshot> read(Descriptor descriptor) {
        return Mono.defer(() -> {
            if (descriptor == null) { return Mono.error(invalid("DESCRIPTOR_REQUIRED")); }
            return rows(descriptor).map(records -> {
                if (records.size() < descriptor.count()) { throw invalid("ARCHIVE_SOURCE_MISSING"); }
                if (records.size() > descriptor.count()) { throw invalid("ARCHIVE_SOURCE_EXTRA"); }
                validateRows(records, descriptor);
                var ordered = new ArrayList<>(records);
                ordered.sort(Comparator.comparingInt(value -> value.getSpec().ordinal()));
                var sources = new ArrayList<V2SourceSnapshot.Source>();
                for (int ordinal = 0; ordinal < ordered.size(); ordinal++) {
                    var spec = ordered.get(ordinal).getSpec();
                    if (spec.ordinal() != ordinal) { throw invalid("ARCHIVE_SOURCE_MISSING"); }
                    sources.add(spec.source());
                }
                // Snapshot validates the original GVK/name order, duplicate identities and whole hash.
                try { return new V2SourceSnapshot.Snapshot(V2SourceSnapshot.FORMAT, sources, descriptor.snapshotSha256()); }
                catch (V2SourceSnapshot.InvalidSnapshot error) { throw invalid(error.code()); }
            });
        });
    }

    private Mono<List<V2MigrationSourceRecord>> rows(Descriptor descriptor) {
        String prefix = prefix(descriptor.taskId());
        // No new spec index is assumed before this archive model is explicitly registered.
        // The name prefix also catches a damaged/misassigned spec on an expected task row.
        return Flux.defer(() -> client.listAll(V2MigrationSourceRecord.class,
                ListOptions.builder().build(), Sort.by("metadata.name")))
            .onErrorMap(error -> storageFailure(error, "ARCHIVE_READ_FAILED"))
            .filter(value -> value.getSpec() != null && descriptor.taskId().equals(value.getSpec().taskId())
                || value.getMetadata() != null && value.getMetadata().getName() != null
                    && value.getMetadata().getName().startsWith(prefix))
            .collectList();
    }

    private Mono<V2MigrationSourceRecord> save(Descriptor descriptor, int ordinal, V2SourceSnapshot.Source source) {
        var expected = new V2MigrationSourceRecord.Spec(descriptor.taskId(), ordinal, source);
        String name = name(descriptor.taskId(), ordinal);
        return fetch(name).flatMap(existing -> {
            requireSame(existing, descriptor, expected);
            return Mono.just(existing);
        }).switchIfEmpty(Mono.defer(() -> {
            var value = new V2MigrationSourceRecord();
            value.setMetadata(RequestIdentity.metadata(name));
            value.getMetadata().setAnnotations(Map.of(SNAPSHOT_HASH, descriptor.snapshotSha256(),
                SNAPSHOT_COUNT, Integer.toString(descriptor.count())));
            value.setSpec(expected);
            return Mono.defer(() -> client.create(value))
                .onErrorMap(error -> storageFailure(error, "ARCHIVE_WRITE_OUTCOME_UNKNOWN"))
                .switchIfEmpty(Mono.error(invalid("ARCHIVE_WRITE_OUTCOME_UNKNOWN")))
                .doOnNext(saved -> requireSame(saved, descriptor, expected))
                .then(Mono.defer(() -> fetch(name)))
                .switchIfEmpty(Mono.error(invalid("ARCHIVE_READBACK_MISSING")))
                .doOnNext(saved -> requireSame(saved, descriptor, expected));
        }));
    }

    private Mono<V2MigrationSourceRecord> fetch(String name) {
        return Mono.defer(() -> client.fetch(V2MigrationSourceRecord.class, name))
            .onErrorMap(error -> storageFailure(error, "ARCHIVE_READ_FAILED"));
    }

    private static void validateExisting(List<V2MigrationSourceRecord> records, Descriptor descriptor,
                                          V2SourceSnapshot.Snapshot snapshot) {
        validateRows(records, descriptor);
        for (var record : records) {
            var expected = new V2MigrationSourceRecord.Spec(descriptor.taskId(), record.getSpec().ordinal(),
                snapshot.sources().get(record.getSpec().ordinal()));
            requireSame(record, descriptor, expected);
        }
    }

    private static void validateRows(List<V2MigrationSourceRecord> records, Descriptor descriptor) {
        var ordinals = new HashSet<Integer>();
        for (var record : records) {
            validateRow(record, descriptor);
            if (!ordinals.add(record.getSpec().ordinal())) { throw invalid("ARCHIVE_ORDINAL_DUPLICATE"); }
        }
    }

    private static void requireSame(V2MigrationSourceRecord record, Descriptor descriptor,
                                     V2MigrationSourceRecord.Spec expected) {
        validateRow(record, descriptor);
        var actual = record.getSpec();
        // API serialization may reorder object keys. Keep the first originalJson verbatim, while
        // Source's validated canonical hash still detects array, value and metadata.version changes.
        if (!expected.taskId().equals(actual.taskId()) || expected.ordinal() != actual.ordinal()
            || !expected.source().identity().equals(actual.source().identity())
            || !expected.source().sha256().equals(actual.source().sha256())) {
            throw invalid("ARCHIVE_SOURCE_CONFLICT");
        }
    }

    private static void validateRow(V2MigrationSourceRecord record, Descriptor descriptor) {
        if (record == null || record.getSpec() == null || record.getSpec().source() == null) {
            throw invalid("ARCHIVE_SOURCE_INVALID");
        }
        var spec = record.getSpec();
        if (!descriptor.taskId().equals(spec.taskId()) || spec.ordinal() < 0 || spec.ordinal() >= descriptor.count()) {
            throw invalid("ARCHIVE_ORDINAL_INVALID");
        }
        var metadata = record.getMetadata();
        if (!QslStorage.API_VERSION.equals(record.getApiVersion())
            || !"V2MigrationSourceRecord".equals(record.getKind()) || metadata == null
            || !name(descriptor.taskId(), spec.ordinal()).equals(metadata.getName())
            || metadata.getDeletionTimestamp() != null) {
            throw invalid("ARCHIVE_IDENTITY_INVALID");
        }
        var annotations = metadata.getAnnotations();
        if (annotations == null || !descriptor.snapshotSha256().equals(annotations.get(SNAPSHOT_HASH))
            || !Integer.toString(descriptor.count()).equals(annotations.get(SNAPSHOT_COUNT))) {
            throw invalid("ARCHIVE_SNAPSHOT_MISMATCH");
        }
    }

    private static String prefix(String taskId) {
        return "v2-source-" + RequestIdentity.digest("v2-migration-source", taskId) + "-";
    }

    private static String name(String taskId, int ordinal) {
        return prefix(taskId) + String.format(Locale.ROOT, "%010d", ordinal);
    }

    private static InvalidArchive invalid(String code) { return new InvalidArchive(code); }

    private static RuntimeException storageFailure(Throwable error, String fallback) {
        if (error instanceof InvalidArchive known) { return known; }
        if (error instanceof V2SourceSnapshot.InvalidSnapshot known) { return invalid(known.code()); }
        return invalid(fallback);
    }

    /** Storage errors deliberately omit client messages/causes, which can embed private source JSON. */
    public static final class InvalidArchive extends IllegalStateException {
        private final String code;
        private InvalidArchive(String code) {
            super("Migration source archive requires review (" + code + ")");
            this.code = code;
        }
        public String code() { return code; }
    }
}
