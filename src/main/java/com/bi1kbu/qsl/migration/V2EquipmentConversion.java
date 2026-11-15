package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.EquipmentModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.Unstructured;

/** Old automatically collected names are proposals, never evidence of an approved model or prior use. */
public final class V2EquipmentConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2EquipmentConversion() { }

    public enum Disposition { PROPOSAL, NON_MODEL_CATEGORY, EMPTY_ENTRY }
    public record Result(String sourceId, Disposition disposition, EquipmentModel model) { }

    public static Result convert(Unstructured source, String targetId) {
        if (source == null) { throw invalid("/", "SOURCE_REQUIRED"); }
        JsonNode raw = JSON.valueToTree(source.getData());
        String sourceId = text(raw, "/metadata/name", 253);
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion", 128))
            || !"EquipmentCatalogEntry".equals(text(raw, "/kind", 64)) || sourceId == null) {
            throw invalid("/kind", "SOURCE_IDENTITY_MISMATCH");
        }
        if (!raw.at("/spec").isObject()) { throw invalid("/spec", "SOURCE_SPEC_REQUIRED"); }
        String type = text(raw, "/spec/type", 32);
        String value = text(raw, "/spec/value", Integer.MAX_VALUE);
        if (type == null && value == null) { return new Result(sourceId, Disposition.EMPTY_ENTRY, null); }
        if ("PWR".equals(type) || "MODE".equals(type)) {
            return new Result(sourceId, Disposition.NON_MODEL_CATEGORY, null);
        }
        EquipmentModel.Category category;
        if ("RIG".equals(type)) { category = EquipmentModel.Category.RIG; }
        else if ("ANT".equals(type)) { category = EquipmentModel.Category.ANTENNA; }
        else { throw invalid("/spec/type", "UNSUPPORTED_SOURCE_CATEGORY"); }
        if (value == null) { throw invalid("/spec/value", "MODEL_NAME_REQUIRED"); }
        if (value.length() > 500) { throw invalid("/spec/value", "FIELD_TOO_LONG"); }
        if (targetId == null || targetId.isBlank() || targetId.length() > 253 || !targetId.equals(targetId.strip())) {
            throw invalid("/targetId", "TARGET_IDENTITY_REQUIRED");
        }
        var model = new EquipmentModel();
        model.setMetadata(RequestIdentity.metadata(targetId));
        model.setSpec(new EquipmentModel.Spec(category, null, value, List.of(), null,
            text(raw, "/spec/remarks", 1000), false, EquipmentModel.Review.PENDING,
            value, null, null, creationTime(raw), null, null));
        // The old UI ignored status.enabled. Do not turn that unused flag into deletion or approval.
        // Raw non-model entries and their original fields remain in migration reconciliation.
        return new Result(sourceId, Disposition.PROPOSAL, model);
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp", 128);
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
    }

    private static String text(JsonNode raw, String path, int length) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        String text = value.textValue();
        if (text.length() > length) { throw invalid(path, "FIELD_TOO_LONG"); }
        return text.isBlank() ? null : text;
    }

    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 equipment requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
