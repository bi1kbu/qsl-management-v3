package com.bi1kbu.qsl.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import run.halo.app.extension.Unstructured;

class V2SourceSnapshotTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void capturesAllSeventeenKindsInGvkAndNameOrderIncludingSameNamesAcrossKinds() {
        var sources = new ArrayList<Unstructured>();
        for (var type : V2SourceCatalog.entries()) { sources.add(source(type.kind(), "same-name")); }
        sources.add(source("CardRecord", "a"));
        Collections.reverse(sources);
        var before = sources.stream().map(source -> JSON.valueToTree(source.getData())).toList();

        var snapshot = V2SourceSnapshot.capture(sources);

        var expected = new ArrayList<>(V2SourceCatalog.entries().stream()
            .map(type -> type.kind() + "/same-name").toList());
        expected.add("CardRecord/a");
        Collections.sort(expected);
        assertThat(snapshot.sources()).extracting(value -> value.identity().kind() + "/" + value.identity().name())
            .containsExactlyElementsOf(expected);
        assertThat(snapshot.sources()).allSatisfy(value -> {
            assertThat(value.identity().group()).isEqualTo(V2SourceCatalog.GROUP);
            assertThat(value.identity().version()).isEqualTo(V2SourceCatalog.VERSION);
        });
        assertThat(sources.stream().map(source -> JSON.valueToTree(source.getData())).toList()).isEqualTo(before);
        V2SourceSnapshot.requireUnchanged(snapshot, sources);
    }

    @Test
    void retainsUnknownFieldsNullsArraysOriginalTextAndAllMetadataWithoutSharingMutableData() throws Exception {
        var input = source("QsoRecord", "one");
        var snapshot = V2SourceSnapshot.capture(List.of(input));
        var entry = snapshot.sources().getFirst();
        var original = JSON.readTree(entry.originalJson());
        assertThat(original).isEqualTo(JSON.readTree(JSON.writeValueAsString(input.getData())));
        assertThat(original.at("/spec/text").textValue()).isEqualTo(" 中文原文,\"引号\"\r\n第二行 ");
        assertThat(original.at("/spec/unknown").isNull()).isTrue();
        assertThat(original.at("/metadata/version").longValue()).isEqualTo(42);
        assertThat(original.at("/metadata/finalizers/0").textValue()).isEqualTo("old-cleanup");
        assertThat(original.at("/unknownTopLevel/retained").textValue()).isEqualTo("原值");

        input.getData().put("spec", Map.of("changed", true));
        entry.read().getData().put("metadata", Map.of("name", "changed"));
        assertThat(JSON.readTree(entry.originalJson())).isEqualTo(original);
        JsonNode reread = JSON.valueToTree(entry.read().getData());
        assertThat(reread).isEqualTo(original);
        assertThat(V2SourceSnapshot.capture(List.of(entry.read())).sha256()).isEqualTo(snapshot.sha256());
        assertThatThrownBy(() -> snapshot.sources().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void fingerprintIgnoresOnlyObjectKeyAndEnumerationOrder() {
        var first = source("QsoRecord", "a");
        var second = source("CardRecord", "z");
        var snapshot = V2SourceSnapshot.capture(List.of(first, second));
        var reordered = V2SourceSnapshot.capture(List.of(reversed(second), reversed(first)));

        assertThat(reordered.sha256()).isEqualTo(snapshot.sha256());
        assertThat(reordered.sources()).extracting(V2SourceSnapshot.Source::sha256)
            .containsExactlyElementsOf(snapshot.sources().stream().map(V2SourceSnapshot.Source::sha256).toList());
        assertThat(reordered.sources().getFirst().originalJson())
            .isNotEqualTo(snapshot.sources().getFirst().originalJson());
        V2SourceSnapshot.requireUnchanged(snapshot, List.of(reversed(second), reversed(first)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"version", "creationTimestamp", "deletionTimestamp", "annotations", "labels",
        "finalizers", "spec", "status", "unknown", "null", "array", "text"})
    void anyOriginalValueChangeInvalidatesThePreviewIncludingMetadataVersion(String field) {
        var input = source("QsoRecord", "one");
        var snapshot = V2SourceSnapshot.capture(List.of(input));
        ObjectNode raw = JSON.valueToTree(input.getData());
        var metadata = (ObjectNode) raw.get("metadata");
        switch (field) {
            case "version" -> metadata.put("version", 43);
            case "creationTimestamp" -> metadata.put("creationTimestamp", "2020-01-02T00:00:00Z");
            case "deletionTimestamp" -> metadata.put("deletionTimestamp", "2026-11-13T00:00:00Z");
            case "annotations", "labels" -> metadata.putObject(field).put("changed", "true");
            case "finalizers" -> metadata.putArray(field).add("different");
            case "spec" -> raw.putObject("spec");
            case "status" -> raw.putObject("status");
            case "unknown" -> raw.remove("unknownTopLevel");
            case "null" -> ((ObjectNode) raw.get("spec")).remove("unknown");
            case "array" -> ((ObjectNode) raw.get("spec")).putArray("values").add(7).addNull().add(true);
            case "text" -> ((ObjectNode) raw.get("spec")).put("text", "中文原文,\"引号\"\r\n第二行");
            default -> throw new AssertionError(field);
        }
        assertCode(() -> V2SourceSnapshot.requireUnchanged(snapshot, List.of(from(raw))), "SOURCE_CHANGED");
    }

    @Test
    void additionsDeletionsAndRenamesInvalidateTheWholeSnapshot() {
        var first = source("QsoRecord", "one");
        var snapshot = V2SourceSnapshot.capture(List.of(first));
        assertCode(() -> V2SourceSnapshot.requireUnchanged(snapshot, List.of()), "SOURCE_CHANGED");
        assertCode(() -> V2SourceSnapshot.requireUnchanged(snapshot,
            List.of(first, source("CardRecord", "two"))), "SOURCE_CHANGED");
        assertCode(() -> V2SourceSnapshot.requireUnchanged(snapshot,
            List.of(source("QsoRecord", "renamed"))), "SOURCE_CHANGED");
        assertThat(V2SourceSnapshot.capture(List.of()).sha256()).matches("[a-f0-9]{64}");
        V2SourceSnapshot.requireUnchanged(V2SourceSnapshot.capture(List.of()), List.of());
    }

    @Test
    void roundTripsPersistedSnapshotAndPreservesDecimalPrecision() throws Exception {
        var input = source("QsoRecord", "one");
        input.getData().put("precise", new BigDecimal("12345678901234567890.012345678900"));
        var snapshot = V2SourceSnapshot.capture(List.of(input));

        var restored = JSON.readValue(JSON.writeValueAsString(snapshot), V2SourceSnapshot.Snapshot.class);

        assertThat(restored).isEqualTo(snapshot);
        assertThat(restored.sources().getFirst().originalJson()).contains("12345678901234567890.012345678900");
        assertThat(restored.sources().getFirst().read().getData().get("precise"))
            .isEqualTo(new BigDecimal("12345678901234567890.012345678900"));
        V2SourceSnapshot.requireUnchanged(restored, List.of(restored.sources().getFirst().read()));
    }

    @Test
    void missingBusinessFieldsAreRetainedForTheSpecificPreflightRatherThanRepairedHere() {
        var input = source("CardRecord", "one");
        input.getData().remove("spec");
        input.getData().put("status", null);
        var snapshot = V2SourceSnapshot.capture(List.of(input));
        assertThat(snapshot.sources().getFirst().read().getData()).doesNotContainKey("spec").containsEntry("status", null);
    }

    @Test
    void diagnosticStringsNeverIncludePrivateOriginalValuesButJsonStillRetainsThem() throws Exception {
        var input = source("SystemSetting", "private-source-name");
        input.getData().put("privateSetting", "synthetic-secret-value");
        var snapshot = V2SourceSnapshot.capture(List.of(input));
        var source = snapshot.sources().getFirst();

        assertThat(snapshot.toString()).isEqualTo("Snapshot[private 2.3.35 sources]");
        assertThat(source.toString()).isEqualTo("Source[private 2.3.35 data]");
        assertThat(JSON.writeValueAsString(snapshot)).contains("synthetic-secret-value");
        assertThat(source.read().getData()).containsEntry("privateSetting", "synthetic-secret-value");
    }

    @Test
    void duplicateIdentityFailsEvenWhenTheTwoCopiesHaveIdenticalContent() {
        var input = source("QsoRecord", "one");
        assertCode(() -> V2SourceSnapshot.capture(List.of(input, input)), "DUPLICATE_SOURCE_IDENTITY");
        assertCode(() -> V2SourceSnapshot.capture(List.of(input, reversed(input))), "DUPLICATE_SOURCE_IDENTITY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"QslAuditLog", "OperationLog", "Attachment", "Qso", "FutureOldKind"})
    void rejectsKindsOutsideTheExplicitOldSourceCatalog(String kind) {
        assertCode(() -> V2SourceSnapshot.capture(List.of(source(kind, "one"))), "SOURCE_KIND_UNSUPPORTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"storage.halo.run/v1alpha1", "qsl-management-v3.bi1kbu.com/v1alpha1",
        "qsl-management.bi1kbu.com/v1beta1", "qsl-management.bi1kbu.com"})
    void rejectsSharedAttachmentsNewBusinessAndWrongOldVersions(String apiVersion) {
        var input = source("QsoRecord", "one");
        input.getData().put("apiVersion", apiVersion);
        assertCode(() -> V2SourceSnapshot.capture(List.of(input)), "SOURCE_GVK_INVALID");
    }

    @Test
    void rejectsMalformedIdentitiesAndMissingInputWithoutLeakingSourceValues() {
        var input = source("QsoRecord", "one");
        for (var name : List.of("", " ", " leading", "trailing ", "x".repeat(254))) {
            input.getData().put("metadata", Map.of("name", name));
            assertCode(() -> V2SourceSnapshot.capture(List.of(input)), "SOURCE_NAME_INVALID");
        }
        input.getData().put("metadata", Map.of("name", 123));
        assertCode(() -> V2SourceSnapshot.capture(List.of(input)), "SOURCE_NAME_INVALID");
        input.getData().remove("metadata");
        assertCode(() -> V2SourceSnapshot.capture(List.of(input)), "SOURCE_NAME_INVALID");
        input.getData().put("kind", 123);
        assertCode(() -> V2SourceSnapshot.capture(List.of(input)), "SOURCE_KIND_UNSUPPORTED");
        input.getData().put("apiVersion", 123);
        assertCode(() -> V2SourceSnapshot.capture(List.of(input)), "SOURCE_GVK_INVALID");
        assertCode(() -> V2SourceSnapshot.capture(null), "SOURCES_REQUIRED");
        assertCode(() -> V2SourceSnapshot.capture(Collections.singletonList(null)), "SOURCE_REQUIRED");
        assertCode(() -> V2SourceSnapshot.requireUnchanged(null, List.of()), "PREVIEW_REQUIRED");
    }

    @Test
    void persistedSourceAndManifestCannotSupplyUnverifiedHashesOrIdentities() {
        var snapshot = V2SourceSnapshot.capture(List.of(source("QsoRecord", "one"), source("CardRecord", "two")));
        var source = snapshot.sources().getFirst();
        assertCode(() -> new V2SourceSnapshot.Source(source.identity(), source.originalJson(), "0".repeat(64)),
            "SOURCE_HASH_MISMATCH");
        assertCode(() -> new V2SourceSnapshot.Source(snapshot.sources().getLast().identity(),
            source.originalJson(), source.sha256()), "SOURCE_IDENTITY_MISMATCH");
        assertCode(() -> new V2SourceSnapshot.Source(source.identity(), "{broken", source.sha256()), "SOURCE_JSON_INVALID");
        assertCode(() -> new V2SourceSnapshot.Source(source.identity(), "{} {}", source.sha256()), "SOURCE_JSON_INVALID");
        assertCode(() -> new V2SourceSnapshot.Source(source.identity(), "{\"kind\":1,\"kind\":2}", source.sha256()),
            "SOURCE_JSON_INVALID");
        assertCode(() -> new V2SourceSnapshot.Source(source.identity(), "[]", source.sha256()), "SOURCE_OBJECT_REQUIRED");
        assertCode(() -> new V2SourceSnapshot.Snapshot(2, snapshot.sources(), snapshot.sha256()), "UNSUPPORTED_SNAPSHOT_FORMAT");
        assertCode(() -> new V2SourceSnapshot.Snapshot(1, snapshot.sources(), "0".repeat(64)), "SNAPSHOT_HASH_MISMATCH");
        assertCode(() -> new V2SourceSnapshot.Snapshot(1,
            List.of(snapshot.sources().getLast(), source), snapshot.sha256()), "SOURCE_ORDER_INVALID");
    }

    private static Unstructured source(String kind, String name) {
        var spec = new LinkedHashMap<String, Object>();
        spec.put("text", " 中文原文,\"引号\"\r\n第二行 ");
        spec.put("unknown", null);
        spec.put("values", java.util.Arrays.asList(true, null, 7));
        var data = new LinkedHashMap<String, Object>();
        data.put("apiVersion", V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION);
        data.put("kind", kind);
        data.put("metadata", new LinkedHashMap<>(Map.of("name", name, "version", 42L,
            "creationTimestamp", "2020-01-01T00:00:00Z", "finalizers", List.of("old-cleanup"),
            "labels", Map.of("old-label", "保留"), "annotations", Map.of("original", "保留"))));
        data.put("spec", spec);
        data.put("status", Map.of("futureStatus", List.of("unknown", "原值")));
        data.put("unknownTopLevel", Map.of("retained", "原值"));
        return new Unstructured(data);
    }

    private static Unstructured reversed(Unstructured source) {
        return from(reverse(JSON.valueToTree(source.getData())));
    }

    private static JsonNode reverse(JsonNode raw) {
        if (raw.isObject()) {
            var fields = new ArrayList<String>();
            raw.fieldNames().forEachRemaining(fields::add);
            Collections.reverse(fields);
            var result = JSON.createObjectNode();
            for (var name : fields) { result.set(name, reverse(raw.get(name))); }
            return result;
        }
        if (raw.isArray()) {
            var result = JSON.createArrayNode();
            raw.forEach(value -> result.add(reverse(value)));
            return result;
        }
        return raw;
    }

    private static Unstructured from(JsonNode raw) {
        return new Unstructured(JSON.convertValue(raw, new TypeReference<Map<String, Object>>() { }));
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(V2SourceSnapshot.InvalidSnapshot.class,
            error -> assertThat(error.code()).isEqualTo(code));
    }
}
