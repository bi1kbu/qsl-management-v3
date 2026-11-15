package com.bi1kbu.qsl.migration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import run.halo.app.extension.Unstructured;

/** Complete old-group API data for preview/execution checks; not a reader, backup or migration executor. */
public final class V2SourceSnapshot {
    public static final int FORMAT = 1;
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .build();
    private static final Comparator<Identity> ORDER = Comparator.comparing(Identity::group)
        .thenComparing(Identity::version).thenComparing(Identity::kind).thenComparing(Identity::name);

    private V2SourceSnapshot() { }

    public record Identity(String group, String version, String kind, String name) { }

    /**
     * originalJson retains every API field, including unknown fields, nulls and all metadata.
     * It is an immutable JSON representation, not the database's original serialized bytes.
     * The hash sorts object keys only; array order, string contents and numeric precision remain.
     */
    public record Source(Identity identity, String originalJson, String sha256) {
        public Source {
            var raw = readJson(originalJson);
            if (!V2SourceSnapshot.identity(raw).equals(identity)) {
                throw invalid("/identity", "SOURCE_IDENTITY_MISMATCH");
            }
            if (!hash(raw).equals(sha256)) { throw invalid("/sha256", "SOURCE_HASH_MISMATCH"); }
        }

        /** Every caller receives an independent object; edits cannot mutate the saved preview. */
        public Unstructured read() {
            return new Unstructured(JSON.convertValue(readJson(originalJson),
                new TypeReference<Map<String, Object>>() { }));
        }

        @Override public String toString() { return "Source[private 2.3.35 data]"; }
    }

    /** Constructors also verify persisted previews rather than trusting their supplied hashes. */
    public record Snapshot(int format, List<Source> sources, String sha256) {
        public Snapshot {
            if (format != FORMAT) { throw invalid("/format", "UNSUPPORTED_SNAPSHOT_FORMAT"); }
            if (sources == null) { throw invalid("/sources", "SOURCES_REQUIRED"); }
            var identities = new HashSet<Identity>();
            Identity previous = null;
            for (var source : sources) {
                if (source == null) { throw invalid("/sources", "SOURCE_REQUIRED"); }
                if (!identities.add(source.identity())) {
                    throw invalid("/sources", "DUPLICATE_SOURCE_IDENTITY");
                }
                if (previous != null && ORDER.compare(previous, source.identity()) > 0) {
                    throw invalid("/sources", "SOURCE_ORDER_INVALID");
                }
                previous = source.identity();
            }
            sources = List.copyOf(sources);
            if (!snapshotHash(sources).equals(sha256)) { throw invalid("/sha256", "SNAPSHOT_HASH_MISMATCH"); }
        }

        @Override public String toString() { return "Snapshot[private 2.3.35 sources]"; }
    }

    /**
     * Supply the complete, successfully read V2SourceReader result while source writes are blocked.
     * The fixed catalog excludes QslAuditLog; shared core Attachments have a separate verification.
     * This pure function cannot prove enumeration completeness or establish a read transaction.
     */
    public static Snapshot capture(List<Unstructured> sources) {
        if (sources == null) { throw invalid("/sources", "SOURCES_REQUIRED"); }
        var result = new ArrayList<Source>();
        for (var source : sources) {
            if (source == null) { throw invalid("/sources", "SOURCE_REQUIRED"); }
            String original = json(source.getData());
            var raw = readJson(original);
            result.add(new Source(identity(raw), original, hash(raw)));
        }
        result.sort(Comparator.comparing(Source::identity, ORDER));
        return new Snapshot(FORMAT, result, snapshotHash(result));
    }

    /**
     * metadata.version participates: any intervening same-site write invalidates the preview,
     * even if business fields were changed back. A native restore requires a fresh preview;
     * this fingerprint is not a cross-restore business revision like the 3.0 task revisions.
     */
    public static void requireUnchanged(Snapshot preview, List<Unstructured> currentSources) {
        if (preview == null) { throw invalid("/", "PREVIEW_REQUIRED"); }
        if (!preview.sha256().equals(capture(currentSources).sha256())) {
            throw invalid("/", "SOURCE_CHANGED");
        }
    }

    private static Identity identity(JsonNode raw) {
        if (!raw.isObject()) { throw invalid("/", "SOURCE_OBJECT_REQUIRED"); }
        var apiVersion = raw.path("apiVersion");
        var kind = raw.path("kind");
        var name = raw.path("metadata").path("name");
        if (!apiVersion.isTextual()
            || !(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(apiVersion.textValue())) {
            throw invalid("/apiVersion", "SOURCE_GVK_INVALID");
        }
        if (!kind.isTextual() || V2SourceCatalog.entries().stream()
            .noneMatch(entry -> entry.kind().equals(kind.textValue()))) {
            throw invalid("/kind", "SOURCE_KIND_UNSUPPORTED");
        }
        if (!name.isTextual() || name.textValue().isBlank() || name.textValue().length() > 253
            || !name.textValue().equals(name.textValue().strip())) {
            throw invalid("/metadata/name", "SOURCE_NAME_INVALID");
        }
        return new Identity(V2SourceCatalog.GROUP, V2SourceCatalog.VERSION, kind.textValue(), name.textValue());
    }

    private static String snapshotHash(List<Source> sources) {
        var manifest = JSON.createObjectNode();
        manifest.put("format", FORMAT);
        var scope = manifest.putArray("sourceTypes");
        V2SourceCatalog.entries().stream().sorted(Comparator.comparing(V2SourceCatalog.SourceType::kind))
            .forEach(entry -> scope.addObject().put("group", V2SourceCatalog.GROUP)
                .put("version", V2SourceCatalog.VERSION).put("kind", entry.kind()));
        var entries = manifest.putArray("sources");
        for (var source : sources) {
            var id = source.identity();
            entries.addObject().put("group", id.group()).put("version", id.version())
                .put("kind", id.kind()).put("name", id.name()).put("sha256", source.sha256());
        }
        return hash(manifest);
    }

    private static JsonNode readJson(String value) {
        if (value == null) { throw invalid("/", "SOURCE_JSON_INVALID"); }
        try {
            var raw = JSON.readTree(value);
            if (raw == null || !raw.isObject()) { throw invalid("/", "SOURCE_OBJECT_REQUIRED"); }
            return raw;
        } catch (JsonProcessingException error) {
            throw invalid("/", "SOURCE_JSON_INVALID");
        }
    }

    private static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw invalid("/", "SOURCE_JSON_INVALID"); }
    }

    private static String hash(JsonNode raw) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(json(ordered(raw)).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private static JsonNode ordered(JsonNode value) {
        if (value.isObject()) {
            var fields = new TreeMap<String, JsonNode>();
            value.fields().forEachRemaining(entry -> fields.put(entry.getKey(), entry.getValue()));
            var result = JSON.createObjectNode();
            fields.forEach((key, child) -> result.set(key, ordered(child)));
            return result;
        }
        if (value.isArray()) {
            var result = JSON.createArrayNode();
            value.forEach(child -> result.add(ordered(child)));
            return result;
        }
        return value;
    }

    private static InvalidSnapshot invalid(String path, String code) { return new InvalidSnapshot(path, code); }

    public static final class InvalidSnapshot extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidSnapshot(String path, String code) {
            super("2.3.35 source snapshot is invalid: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
