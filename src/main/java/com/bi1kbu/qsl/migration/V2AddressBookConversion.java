package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.SharedProfile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import run.halo.app.extension.Unstructured;

/** Converts old addresses into reviewed shared subjects without merging their individual contact facts. */
public final class V2AddressBookConversion {
    private static final ObjectMapper JSON = new ObjectMapper();

    private V2AddressBookConversion() { }

    public record Group(String subject, List<String> sourceIds) {
        public Group { sourceIds = List.copyOf(sourceIds); }
    }

    /** Each old row has its own explicit address ID, including rows with identical address content. */
    public record Target(String subject, String profileId, Map<String, String> addressIdsBySource) { }

    /** Uses the established callsign subject rule; complex identities require review rather than guessing. */
    public static List<Group> groups(List<Unstructured> sources) {
        var groups = new LinkedHashMap<String, List<String>>();
        for (var row : read(sources)) {
            groups.computeIfAbsent(row.subject(), ignored -> new ArrayList<>()).add(row.id());
        }
        return groups.entrySet().stream().map(entry -> new Group(entry.getKey(), entry.getValue())).toList();
    }

    public static List<SharedProfile> convert(List<Unstructured> sources, List<Target> targets) {
        var grouped = new LinkedHashMap<String, List<Source>>();
        for (var row : read(sources)) {
            grouped.computeIfAbsent(row.subject(), ignored -> new ArrayList<>()).add(row);
        }
        if (targets == null) { throw invalid(null, "/target", "TARGET_MAPPING_REQUIRED"); }
        var bySubject = new LinkedHashMap<String, Target>();
        var profileIds = new HashSet<String>();
        var addressIds = new HashSet<String>();
        for (var target : targets) {
            if (target == null || target.subject() == null || !grouped.containsKey(target.subject())) {
                throw invalid(null, "/target/subject", "TARGET_SUBJECT_MISMATCH");
            }
            if (bySubject.putIfAbsent(target.subject(), target) != null) {
                throw invalid(null, "/target/subject", "DUPLICATE_TARGET_SUBJECT");
            }
            requireId(target.profileId(), "/target/profileId");
            if (!profileIds.add(target.profileId())) {
                throw invalid(null, "/target/profileId", "DUPLICATE_TARGET_PROFILE_ID");
            }
            Set<String> expected = new HashSet<>();
            grouped.get(target.subject()).forEach(row -> expected.add(row.id()));
            if (target.addressIdsBySource() == null || !expected.equals(target.addressIdsBySource().keySet())) {
                throw invalid(null, "/target/addressIdsBySource", "ADDRESS_MAPPING_MISMATCH");
            }
            for (String id : target.addressIdsBySource().values()) {
                requireId(id, "/target/addressIdsBySource");
                if (!addressIds.add(id)) {
                    throw invalid(null, "/target/addressIdsBySource", "DUPLICATE_TARGET_ADDRESS_ID");
                }
            }
        }
        if (!bySubject.keySet().equals(grouped.keySet())) {
            throw invalid(null, "/target", "TARGET_MAPPING_MISMATCH");
        }

        var result = new ArrayList<SharedProfile>();
        for (var group : grouped.entrySet()) {
            var target = bySubject.get(group.getKey());
            var addresses = new ArrayList<SharedProfile.Address>();
            for (var row : group.getValue()) {
                var raw = row.raw();
                addresses.add(new SharedProfile.Address(target.addressIdsBySource().get(row.id()),
                    text(raw, row.position(), "/spec/name", 200),
                    text(raw, row.position(), "/spec/destinationCountry", 200),
                    null, text(raw, row.position(), "/spec/address", 2000),
                    text(raw, row.position(), "/spec/postalCode", 32),
                    text(raw, row.position(), "/spec/telephone", 64),
                    text(raw, row.position(), "/spec/email", 320),
                    text(raw, row.position(), "/spec/addressRemarks", 2000),
                    null, null, false, null, creationTime(row), null, null));
            }
            var profile = new SharedProfile();
            profile.setMetadata(RequestIdentity.metadata(target.profileId()));
            // The new aggregate has no historical author or creation time. Each address keeps its own time.
            profile.setSpec(new SharedProfile.Spec(group.getKey(), null, null, false,
                List.of(), addresses, null, null, null, null, null));
            result.add(profile);
        }
        return List.copyOf(result);
    }

    private record Source(int position, String id, String subject, JsonNode raw) { }

    private static List<Source> read(List<Unstructured> sources) {
        if (sources == null) { throw invalid(null, "/", "SOURCE_REQUIRED"); }
        var result = new ArrayList<Source>();
        var identities = new HashSet<String>();
        for (int index = 0; index < sources.size(); index++) {
            int position = index + 1;
            var source = sources.get(index);
            if (source == null) { throw invalid(position, "/", "SOURCE_REQUIRED"); }
            JsonNode raw = JSON.valueToTree(source.getData());
            String id = text(raw, position, "/metadata/name", 253);
            if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, position, "/apiVersion", 128))
                || !"AddressBookEntry".equals(text(raw, position, "/kind", 64)) || id == null || id.isBlank()) {
                throw invalid(position, "/metadata", "SOURCE_IDENTITY_MISMATCH");
            }
            if (!identities.add(id)) { throw invalid(position, "/metadata/name", "DUPLICATE_SOURCE_IDENTITY"); }
            if (!raw.at("/spec").isObject()) { throw invalid(position, "/spec", "SOURCE_SPEC_REQUIRED"); }
            String call = text(raw, position, "/spec/callSign", 64);
            String subject = CallsignSubject.suggestion(call);
            if (subject == null) { throw invalid(position, "/spec/callSign", "SUBJECT_REVIEW_REQUIRED"); }
            result.add(new Source(position, id, subject, raw));
        }
        return result;
    }

    private static Instant creationTime(Source row) {
        String value = text(row.raw(), row.position(), "/metadata/creationTimestamp", 128);
        if (value == null) { return null; }
        try { return Instant.parse(value); }
        catch (DateTimeException error) {
            throw invalid(row.position(), "/metadata/creationTimestamp", "INVALID_CREATION_TIME");
        }
    }

    private static String text(JsonNode raw, Integer position, String path, int maximum) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(position, path, "INVALID_FIELD_TYPE"); }
        String text = value.textValue();
        if (text.length() > maximum) { throw invalid(position, path, "FIELD_TOO_LONG"); }
        return text;
    }

    private static void requireId(String value, String path) {
        if (value == null || value.isBlank() || value.length() > 253 || !value.equals(value.strip())) {
            throw invalid(null, path, "INVALID_TARGET_IDENTITY");
        }
    }

    private static InvalidConversion invalid(Integer position, String path, String code) {
        return new InvalidConversion(position, path, code);
    }

    public static final class InvalidConversion extends IllegalArgumentException {
        private final Integer sourcePosition;
        private final String path;
        private final String code;
        private InvalidConversion(Integer sourcePosition, String path, String code) {
            super("2.3.35 address requires review at row " + sourcePosition + ": " + path + " (" + code + ")");
            this.sourcePosition = sourcePosition;
            this.path = path;
            this.code = code;
        }
        public Integer sourcePosition() { return sourcePosition; }
        public String path() { return path; }
        public String code() { return code; }
    }
}
