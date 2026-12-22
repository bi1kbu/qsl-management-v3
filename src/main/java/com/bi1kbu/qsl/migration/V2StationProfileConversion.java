package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.callsign.CallsignProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Locale;
import run.halo.app.extension.Unstructured;

/** Keeps each language as recorded; shared old contact fields seed two independent groups once. */
public final class V2StationProfileConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2StationProfileConversion() { }

    /** Keeps the source text for review, including any spelling or format the new fields cannot accept. */
    public record Result(String sourceId, String sourceCallsign, CallsignProfile profile, String remarks) { }

    static String mainCallsign(List<Result> profiles) {
        if (profiles.size() != 1 || profiles.getFirst().sourceCallsign() == null) { return null; }
        String callsign = profiles.getFirst().sourceCallsign().strip();
        return callsign.matches("[A-Za-z0-9]{1,64}") && !callsign.equalsIgnoreCase("ALL")
            ? callsign.toUpperCase(Locale.ROOT) : null;
    }

    public static Result convert(Unstructured source) {
        if (source == null) { throw invalid("/", "SOURCE_REQUIRED"); }
        JsonNode raw = JSON.valueToTree(source.getData());
        String sourceId = text(raw, "/metadata/name", 253);
        if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion", 128))
            || !"StationProfile".equals(text(raw, "/kind", 64)) || sourceId == null) {
            throw invalid("/metadata", "SOURCE_IDENTITY_MISMATCH");
        }
        if (!raw.at("/spec").isObject()) { throw invalid("/spec", "SOURCE_SPEC_REQUIRED"); }

        String postalCode = text(raw, "/spec/myPostalCode", 32);
        String phone = text(raw, "/spec/myTelephone", 64);
        String email = text(raw, "/spec/myEmail", 320);
        // Explicitly approved migration mapping; later profile edits do not synchronize the groups.
        var profile = new CallsignProfile(null,
            null, text(raw, "/spec/myAddress", 2000), text(raw, "/spec/myName", 200),
            postalCode, null, phone, email,
            null, text(raw, "/spec/myAddressEn", 2000), text(raw, "/spec/myNameEn", 200),
            postalCode, null, phone, email);
        return new Result(sourceId, text(raw, "/spec/myCallSign", 64), profile,
            text(raw, "/spec/stationRemarks", Integer.MAX_VALUE));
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
            super("2.3.35 station profile requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
