package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardDesignOrder;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import run.halo.app.extension.Extension;
import run.halo.app.extension.GroupVersionKind;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Unstructured;
import run.halo.app.infra.utils.JsonUtils;

/**
 * Persists and executes the frozen target list on a dedicated blocking worker.
 * The caller must register the schemas, authorize the operator, freeze and verify the source,
 * establish an empty target before first execution, and exclusively hold the maintenance task
 * and HTTP maintenance barrier throughout preparation/execution. This class neither acquires
 * nor releases those barriers, and never retries or turns a failed write into task completion.
 * After restart the caller must explicitly resume the same persisted Descriptor.
 */
public final class V2MigrationWriter {
    private static final String API_VERSION = QslStorage.API_VERSION;
    private static final String MANIFEST_HASH = "qsl-management/migration-manifest-sha256";
    private static final String MANIFEST_COUNT = "qsl-management/migration-manifest-count";
    private static final String MANIFEST_CALLSIGN = "qsl-management/migration-callsign-id";
    private static final ObjectMapper JSON = JsonUtils.mapper().copy()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    // Halo's bean mapper omits null map values. A native raw Extension may contain explicit
    // nulls from @JsonInclude(ALWAYS) fields, which must survive full-content readback checks.
    private static final ObjectMapper RAW_JSON = new ObjectMapper();
    private static final List<Class<? extends Extension>> TYPES = List.of(
        CallsignInstance.class, Activity.class, SharedProfile.class, Bureau.class,
        EquipmentModel.class, CardDesign.class, CardDesignOrder.class, Qso.class,
        Card.class, ReceivedItem.class, CardApplication.class);
    private final ReactiveExtensionClient client;

    public V2MigrationWriter(ReactiveExtensionClient client) {
        this.client = Objects.requireNonNull(client);
    }

    /** Persist this descriptor only after prepare returns; it binds the entire ordered manifest. */
    public record Descriptor(String taskId, String callsignId, int count, String manifestHash) { }

    /**
     * Saves immutable expected JSON before any business writes. A partial preparation can be
     * repeated with exactly the same plan; an existing item is never replaced or reset.
     */
    public Descriptor prepare(String taskId, V2MigrationTargets.Plan plan) {
        requireText(taskId, "TASK_ID_REQUIRED");
        Objects.requireNonNull(plan, "Plan is required");
        requireText(plan.callsignId(), "CALLSIGN_ID_REQUIRED");
        if (plan.records().isEmpty()) { throw invalid("EMPTY_TARGET_PLAN", 0); }
        var specs = new ArrayList<V2MigrationItem.Spec>();
        var identities = new HashSet<String>();
        for (var target : plan.records()) {
            int ordinal = specs.size() + 1;
            if (target == null || !TYPES.contains(target.getClass())) {
                throw invalid("UNSUPPORTED_TARGET_TYPE", ordinal);
            }
            String expected = json(target);
            var spec = new V2MigrationItem.Spec(taskId, ordinal, target.getKind(),
                target.getMetadata() == null ? null : target.getMetadata().getName(),
                expected, sha256(expected));
            validateSpec(spec);
            if (!identities.add(spec.targetKind() + "/" + spec.targetName())) {
                throw invalid("DUPLICATE_TARGET", ordinal);
            }
            specs.add(spec);
        }
        var descriptor = new Descriptor(taskId, plan.callsignId(), specs.size(),
            manifestHash(taskId, plan.callsignId(), specs));
        // A saved prefix already binds the whole plan, including its not-yet-saved suffix.
        // Validate it before adding anything; a changed plan must not leave extra intent items.
        for (var existing : taskItems(taskId, () -> { })) {
            int ordinal = existing.getSpec().ordinal();
            if (ordinal < 1 || ordinal > specs.size()) { throw invalid("MANIFEST_ORDINAL_MISMATCH", ordinal); }
            requireItem(existing, specs.get(ordinal - 1), descriptor);
        }
        for (var spec : specs) {
            var existing = client.fetch(V2MigrationItem.class, itemName(spec)).block();
            if (existing == null) {
                var item = new V2MigrationItem();
                item.setMetadata(RequestIdentity.metadata(itemName(spec)));
                item.getMetadata().setAnnotations(Map.of(MANIFEST_HASH, descriptor.manifestHash(),
                    MANIFEST_COUNT, Integer.toString(descriptor.count()), MANIFEST_CALLSIGN, descriptor.callsignId()));
                item.setSpec(spec);
                item.setState(V2MigrationItem.State.PENDING);
                if (client.create(item).block() == null) {
                    throw invalid("ITEM_CREATE_NO_RESULT", spec.ordinal());
                }
                existing = readItem(spec, descriptor);
            }
            requireItem(existing, spec, descriptor);
        }
        manifest(descriptor, () -> { });
        return descriptor;
    }

    /**
     * The persisted WRITING transition is the proof that a matching object may belong to this
     * task. PENDING never adopts an existing object, even when its entire content is identical.
     * Failures, cancellation and unknown write outcomes propagate, retaining resumable intent.
     */
    public void execute(Descriptor descriptor, Runnable checkRunning) {
        Objects.requireNonNull(checkRunning, "Running check is required");
        var items = manifest(descriptor, checkRunning);
        for (var planned : items) {
            checkRunning.run();
            var spec = planned.getSpec();
            var item = readItem(spec, descriptor);
            var existing = readTarget(spec);
            if (item.getState() == V2MigrationItem.State.PENDING) {
                if (existing != null) { throw invalid("PENDING_TARGET_ALREADY_EXISTS", spec.ordinal()); }
                item = transition(item, V2MigrationItem.State.WRITING, descriptor);
                checkRunning.run();
            }
            if (item.getState() == V2MigrationItem.State.WRITING) {
                // Re-read after persisting the intent; never trust a stale absence or create result.
                existing = readTarget(spec);
                if (existing == null) {
                    checkRunning.run();
                    if (client.create(targetCopy(spec)).block() == null) {
                        throw invalid("TARGET_CREATE_NO_RESULT", spec.ordinal());
                    }
                    existing = readTarget(spec);
                }
                requireTarget(spec, existing);
                checkRunning.run();
                transition(item, V2MigrationItem.State.WRITTEN, descriptor);
            } else {
                requireTarget(spec, existing);
            }
        }
        // A later write must not hide an earlier record disappearing or changing underneath us.
        for (var item : manifest(descriptor, checkRunning)) {
            checkRunning.run();
            if (item.getState() != V2MigrationItem.State.WRITTEN) {
                throw invalid("ITEM_NOT_WRITTEN", item.getSpec().ordinal());
            }
            requireTarget(item.getSpec(), readTarget(item.getSpec()));
        }
        checkRunning.run();
    }

    private List<V2MigrationItem> manifest(Descriptor descriptor, Runnable checkRunning) {
        Objects.requireNonNull(descriptor, "Descriptor is required");
        requireText(descriptor.taskId(), "TASK_ID_REQUIRED");
        requireText(descriptor.callsignId(), "CALLSIGN_ID_REQUIRED");
        if (descriptor.count() < 1) { throw invalid("INVALID_MANIFEST_COUNT", 0); }
        if (descriptor.manifestHash() == null || !descriptor.manifestHash().matches("[0-9a-f]{64}")) {
            throw invalid("MANIFEST_HASH_INVALID", 0);
        }
        checkRunning.run();
        var items = taskItems(descriptor.taskId(), checkRunning);
        if (items.size() != descriptor.count()) { throw invalid("MANIFEST_COUNT_MISMATCH", 0); }
        items.sort(Comparator.comparingInt(value -> value.getSpec().ordinal()));
        var specs = new ArrayList<V2MigrationItem.Spec>();
        var identities = new HashSet<String>();
        for (var item : items) {
            checkRunning.run();
            var spec = item.getSpec();
            validateSpec(spec);
            requireItem(item, spec, descriptor);
            if (spec.ordinal() != specs.size() + 1) { throw invalid("MANIFEST_ORDINAL_MISMATCH", spec.ordinal()); }
            if (!identities.add(spec.targetKind() + "/" + spec.targetName())) {
                throw invalid("DUPLICATE_TARGET", spec.ordinal());
            }
            specs.add(spec);
        }
        if (!manifestHash(descriptor.taskId(), descriptor.callsignId(), specs).equals(descriptor.manifestHash())) {
            throw invalid("MANIFEST_HASH_MISMATCH", 0);
        }
        return items;
    }

    private List<V2MigrationItem> taskItems(String taskId, Runnable checkRunning) {
        var items = new ArrayList<V2MigrationItem>();
        for (var item : client.listAll(V2MigrationItem.class, ListOptions.builder().build(),
            Sort.by("metadata.name")).toIterable()) {
            checkRunning.run();
            if (item.getSpec() != null && taskId.equals(item.getSpec().taskId())) { items.add(item); }
        }
        return items;
    }

    private V2MigrationItem readItem(V2MigrationItem.Spec spec, Descriptor descriptor) {
        var item = client.fetch(V2MigrationItem.class, itemName(spec)).block();
        requireItem(item, spec, descriptor);
        return item;
    }

    private static void requireItem(V2MigrationItem item, V2MigrationItem.Spec spec, Descriptor descriptor) {
        if (item == null || item.getMetadata() == null
            || !itemName(spec).equals(item.getMetadata().getName())
            || item.getMetadata().getDeletionTimestamp() != null || item.getState() == null
            || !spec.equals(item.getSpec())) {
            throw invalid("ITEM_MISSING_OR_CHANGED", spec.ordinal());
        }
        var annotations = item.getMetadata().getAnnotations();
        if (annotations == null || !descriptor.manifestHash().equals(annotations.get(MANIFEST_HASH))
            || !Integer.toString(descriptor.count()).equals(annotations.get(MANIFEST_COUNT))
            || !descriptor.callsignId().equals(annotations.get(MANIFEST_CALLSIGN))) {
            throw invalid("ITEM_MANIFEST_BINDING_CHANGED", spec.ordinal());
        }
    }

    private V2MigrationItem transition(V2MigrationItem item, V2MigrationItem.State state, Descriptor descriptor) {
        var update = JSON.convertValue(item, V2MigrationItem.class);
        update.setState(state);
        // The fetched Halo metadata.version is preserved for optimistic locking, never retried.
        if (client.update(update).block() == null) {
            throw invalid("ITEM_UPDATE_NO_RESULT", item.getSpec().ordinal());
        }
        var saved = readItem(item.getSpec(), descriptor);
        if (saved.getState() != state) { throw invalid("ITEM_STATE_CHANGED", item.getSpec().ordinal()); }
        return saved;
    }

    private Unstructured readTarget(V2MigrationItem.Spec spec) {
        return client.fetch(GroupVersionKind.fromExtension(type(spec.targetKind())), spec.targetName()).block();
    }

    private static void requireTarget(V2MigrationItem.Spec spec, Unstructured target) {
        if (target == null) { throw invalid("TARGET_MISSING", spec.ordinal()); }
        // Round-trip both through JSON so Java Integer versus Long is not a content difference.
        if (!canonical(parse(spec.expectedJson())).equals(canonical(rawTarget(target)))) {
            throw invalid("TARGET_CONTENT_CHANGED", spec.ordinal());
        }
    }

    private static JsonNode rawTarget(Unstructured target) {
        try { return parse(RAW_JSON.writeValueAsString(target.getData())); }
        catch (JsonProcessingException error) { throw invalid("TARGET_JSON_INVALID", 0); }
    }

    private static Extension targetCopy(V2MigrationItem.Spec spec) {
        try {
            // Halo create mutates metadata; never submit the frozen plan object itself.
            return JSON.readValue(spec.expectedJson(), type(spec.targetKind()));
        } catch (JsonProcessingException error) {
            throw invalid("TARGET_JSON_INVALID", spec.ordinal());
        }
    }

    private static void validateSpec(V2MigrationItem.Spec spec) {
        requireText(spec.taskId(), "TASK_ID_REQUIRED");
        requireText(spec.targetName(), "TARGET_NAME_REQUIRED");
        if (spec.ordinal() < 1) { throw invalid("INVALID_ITEM_ORDINAL", spec.ordinal()); }
        type(spec.targetKind());
        var target = parse(spec.expectedJson());
        if (!API_VERSION.equals(target.path("apiVersion").asText())
            || !spec.targetKind().equals(target.path("kind").asText())
            || !spec.targetName().equals(target.path("metadata").path("name").asText())
            || !target.path("metadata").path("deletionTimestamp").isNull()
                && !target.path("metadata").path("deletionTimestamp").isMissingNode()) {
            throw invalid("TARGET_IDENTITY_INVALID", spec.ordinal());
        }
        if (!sha256(spec.expectedJson()).equals(spec.sha256())) {
            throw invalid("TARGET_HASH_MISMATCH", spec.ordinal());
        }
        // Verify deserialization now so a late corrupt item cannot allow earlier business writes.
        targetCopy(spec);
    }

    private static Class<? extends Extension> type(String kind) {
        return TYPES.stream().filter(value -> GroupVersionKind.fromExtension(value).kind().equals(kind))
            .findFirst().orElseThrow(() -> invalid("UNSUPPORTED_TARGET_TYPE", 0));
    }

    private static JsonNode canonical(JsonNode value) {
        var copy = value.deepCopy();
        if (!(copy.get("metadata") instanceof ObjectNode metadata)) {
            throw invalid("TARGET_METADATA_INVALID", 0);
        }
        metadata.remove(List.of("version", "creationTimestamp"));
        return copy;
    }

    private static JsonNode parse(String value) {
        if (value == null) { throw invalid("TARGET_JSON_INVALID", 0); }
        try {
            var node = JSON.readTree(value);
            if (node == null || !node.isObject()) { throw invalid("TARGET_JSON_INVALID", 0); }
            return node;
        } catch (JsonProcessingException error) {
            // Parser messages can contain the private JSON input.
            throw invalid("TARGET_JSON_INVALID", 0);
        }
    }

    private static String json(Object value) {
        try { return JSON.writeValueAsString(sortKeys(JSON.valueToTree(value))); }
        catch (JsonProcessingException error) { throw invalid("TARGET_JSON_INVALID", 0); }
    }

    /** Object key order is not business content; strings and array order are preserved exactly. */
    private static JsonNode sortKeys(JsonNode value) {
        if (value.isObject()) {
            var result = JSON.createObjectNode();
            var keys = new ArrayList<String>();
            value.fieldNames().forEachRemaining(keys::add);
            keys.stream().sorted().forEach(key -> result.set(key, sortKeys(value.get(key))));
            return result;
        }
        if (value.isArray()) {
            var result = JSON.createArrayNode();
            value.forEach(element -> result.add(sortKeys(element)));
            return result;
        }
        return value;
    }

    private static String itemName(V2MigrationItem.Spec spec) {
        return "v2-migration-item-" + UUID.nameUUIDFromBytes(
            (spec.taskId() + ":" + spec.ordinal()).getBytes(StandardCharsets.UTF_8));
    }

    private static String manifestHash(String taskId, String callsignId, List<V2MigrationItem.Spec> specs) {
        var values = new ArrayList<String>();
        values.add(taskId);
        values.add(callsignId);
        values.add(Integer.toString(specs.size()));
        for (var spec : specs) {
            values.add(Integer.toString(spec.ordinal()));
            values.add(spec.targetKind());
            values.add(spec.targetName());
            values.add(spec.sha256());
        }
        return RequestIdentity.digest(values.toArray(String[]::new));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM does not provide SHA-256", error);
        }
    }

    private static void requireText(String value, String code) {
        if (value == null || value.isBlank()) { throw invalid(code, 0); }
    }

    private static IllegalStateException invalid(String code, int ordinal) {
        return new IllegalStateException(code + " (ordinal " + ordinal + ")");
    }
}
