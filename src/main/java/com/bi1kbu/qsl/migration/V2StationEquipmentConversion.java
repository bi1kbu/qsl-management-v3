package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.Activity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.web.server.ResponseStatusException;
import run.halo.app.extension.Unstructured;

/** Projects old station combinations into default-activity candidates; never changes QSOs or model libraries. */
public final class V2StationEquipmentConversion {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern WATTS = Pattern.compile("([0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)\\s*(?:[Ww]|[Ww]atts?|瓦特?)?");

    private V2StationEquipmentConversion() { }

    public enum PowerDisposition { WATTS, BLANK, UNCONVERTED }
    public record PowerReview(String original, String watts, PowerDisposition disposition) { }

    /** Values retain original spelling, spacing, order and grouping; null lists remain distinct from empty lists. */
    public record SourceReview(String sourceId, String rigName, List<String> antennas, List<PowerReview> powers,
                               List<String> modes, String remarks, Boolean enabled) {
        public SourceReview {
            antennas = antennas == null ? null : List.copyOf(antennas);
            powers = powers == null ? null : List.copyOf(powers);
            modes = modes == null ? null : List.copyOf(modes);
        }
    }

    /** Persist candidates with no explicit defaults; a sole candidate is derived by the normal activity contract. */
    public record Result(Activity.Candidates candidates, List<SourceReview> reconciliation) {
        public Result { reconciliation = List.copyOf(reconciliation); }
        public Activity.Defaults effectiveDefaults() { return Activity.Defaults.effective(candidates, null); }
    }

    public static Result convert(List<Unstructured> sources) {
        if (sources == null) { throw invalid("/", "SOURCES_REQUIRED"); }
        var rigs = new LinkedHashSet<String>();
        var antennas = new LinkedHashSet<String>();
        var powers = new LinkedHashSet<String>();
        var identities = new HashSet<String>();
        var reviews = new ArrayList<SourceReview>();
        for (var source : sources) {
            if (source == null) { throw invalid("/", "SOURCE_REQUIRED"); }
            JsonNode raw = JSON.valueToTree(source.getData());
            String id = text(raw, "/metadata/name");
            if (!(V2SourceCatalog.GROUP + "/" + V2SourceCatalog.VERSION).equals(text(raw, "/apiVersion"))
                || !"StationEquipment".equals(text(raw, "/kind")) || id == null || id.isBlank()
                || id.length() > 253 || !id.equals(id.strip())) {
                throw invalid("/metadata", "SOURCE_IDENTITY_MISMATCH");
            }
            if (!raw.at("/spec").isObject()) { throw invalid("/spec", "SOURCE_SPEC_REQUIRED"); }
            if (!identities.add(id)) { throw invalid("/metadata/name", "DUPLICATE_SOURCE_ID"); }
            String rig = text(raw, "/spec/rigName");
            List<String> sourceAntennas = texts(raw, "/spec/antennas");
            List<String> sourcePowers = texts(raw, "/spec/powers");
            List<String> modes = texts(raw, "/spec/modes");
            String remarks = text(raw, "/spec/remarks");
            Boolean enabled = flag(raw, "/status/enabled");
            addName(rigs, rig, "/spec/rigName");
            if (sourceAntennas != null) {
                for (int index = 0; index < sourceAntennas.size(); index++) {
                    addName(antennas, sourceAntennas.get(index), "/spec/antennas/" + index);
                }
            }
            List<PowerReview> powerReviews = null;
            if (sourcePowers != null) {
                powerReviews = new ArrayList<>();
                for (int index = 0; index < sourcePowers.size(); index++) {
                    String path = "/spec/powers/" + index;
                    var power = power(sourcePowers.get(index), path);
                    powerReviews.add(power);
                    if (power.disposition() == PowerDisposition.WATTS) { add(powers, power.watts(), path); }
                }
            }
            // The old UI did not filter status.enabled. Its spelling and value belong to reconciliation,
            // not a new disable switch or a reason to discard these candidate values.
            reviews.add(new SourceReview(id, rig, sourceAntennas, powerReviews, modes, remarks, enabled));
        }
        var candidates = new Activity.Candidates(List.copyOf(rigs), List.copyOf(antennas), List.of(),
            List.copyOf(powers), List.of(), List.of());
        return new Result(candidates, reviews);
    }

    private static void addName(Set<String> candidates, String original, String path) {
        String value;
        try { value = InputText.optional(original, "活动候选", 500); }
        catch (ResponseStatusException error) { throw invalid(path, "CANDIDATE_TOO_LONG"); }
        if (value != null) { add(candidates, value, path); }
    }

    private static void add(Set<String> candidates, String value, String path) {
        // Activity candidate identity is case-sensitive after stripping whitespace; numeric powers
        // have already been normalized. Preserve the first occurrence rather than choosing a default.
        candidates.add(value);
        if (candidates.size() > 50) { throw invalid(path, "TOO_MANY_CANDIDATES"); }
    }

    private static PowerReview power(String original, String path) {
        if (original.isBlank()) { return new PowerReview(original, null, PowerDisposition.BLANK); }
        var match = WATTS.matcher(original.strip());
        if (!match.matches()) { return new PowerReview(original, null, PowerDisposition.UNCONVERTED); }
        String watts = new BigDecimal(match.group(1)).stripTrailingZeros().toPlainString();
        if (watts.length() > 32) { throw invalid(path, "POWER_CANDIDATE_TOO_LONG"); }
        return new PowerReview(original, watts, PowerDisposition.WATTS);
    }

    private static List<String> texts(JsonNode raw, String path) {
        var values = raw.at(path);
        if (values.isMissingNode() || values.isNull()) { return null; }
        if (!values.isArray()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        var result = new ArrayList<String>();
        for (int index = 0; index < values.size(); index++) {
            var value = values.get(index);
            if (!value.isTextual()) { throw invalid(path + "/" + index, "INVALID_FIELD_TYPE"); }
            result.add(value.textValue());
        }
        return List.copyOf(result);
    }

    private static String text(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.textValue();
    }

    private static Boolean flag(JsonNode raw, String path) {
        var value = raw.at(path);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isBoolean()) { throw invalid(path, "INVALID_FIELD_TYPE"); }
        return value.booleanValue();
    }

    private static InvalidConversion invalid(String path, String code) { return new InvalidConversion(path, code); }
    public static final class InvalidConversion extends IllegalArgumentException {
        private final String path;
        private final String code;
        private InvalidConversion(String path, String code) {
            super("2.3.35 station equipment requires review: " + path + " (" + code + ")");
            this.path = path;
            this.code = code;
        }
        public String path() { return path; }
        public String code() { return code; }
    }
}
