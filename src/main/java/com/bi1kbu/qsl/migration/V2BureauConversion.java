package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.Bureau;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import run.halo.app.extension.Unstructured;

/** Carries the old selectable directory forward; missing country is not guessed or made up. */
public final class V2BureauConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2BureauConversion() { }

    public static Bureau convert(Unstructured source, String targetId) {
        if (targetId == null || targetId.isBlank() || targetId.length() > 253 || !targetId.equals(targetId.strip())) {
            throw invalid("/targetId", "INVALID_TARGET_IDENTITY");
        }
        if (source == null) { throw invalid("/", "SOURCE_REQUIRED"); }
        JsonNode raw = JSON.valueToTree(source.getData());
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion", 128))
            || !"BureauEntry".equals(text(raw, "/kind", 64)) || text(raw, "/metadata/name", 253) == null) {
            throw invalid("/metadata", "SOURCE_IDENTITY_MISMATCH");
        }
        if (!raw.at("/spec").isObject()) { throw invalid("/spec", "SOURCE_SPEC_REQUIRED"); }
        String name = text(raw, "/spec/bureauName", 200);
        String address = text(raw, "/spec/address", 2000);
        if (name == null) { throw invalid("/spec/bureauName", "NAME_REQUIRED"); }
        if (address == null) { throw invalid("/spec/address", "ADDRESS_REQUIRED"); }
        var bureau = new Bureau();
        bureau.setMetadata(RequestIdentity.metadata(targetId));
        // The old card-issuing UI used bureauName as the recipient and had no enabled switch.
        // syncStatus is not a disable decision; no verification time or historical editor is inferred.
        bureau.setSpec(new Bureau.Spec(name, text(raw, "/spec/destinationCountry", 200), name, null, address,
            text(raw, "/spec/postalCode", 40), null, text(raw, "/spec/telephone", 100), null,
            text(raw, "/spec/addressRemarks", 2000), null, true, false,
            null, creationTime(raw), null, null));
        return bureau;
    }

    private static Instant creationTime(JsonNode raw) {
        String value = text(raw, "/metadata/creationTimestamp", 128);
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) { throw invalid("/metadata/creationTimestamp", "INVALID_CREATION_TIME"); }
    }

    private static String text(JsonNode raw, String path, int maxLength) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        String text = value.textValue();
        if (text.length() > maxLength) { throw invalid(path, "FIELD_TOO_LONG"); }
        return text.isBlank() ? null : text;
    }

    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 bureau requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
