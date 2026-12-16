package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "Activity",
    plural = "activities", singular = "activity")
public class Activity extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private Details details;
    private String creationDigest;

    public Details getDetails() { return details; }
    public void setDetails(Details details) { this.details = details; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }

    /** Published default activities predate editable station details. */
    public Details details() { return details == null ? Details.empty() : details; }

    public List<String> tags() { return details().tags(); }

    public Mode effectiveMode() { return details().mode() == null ? Mode.REGULAR : details().mode(); }

    /** Legacy regular activities inherit the default layout. An explicit preset controls the optional fields. */
    public ContestPreset effectiveRegularPreset() {
        var preset = details().regularPreset();
        return preset == null ? ContestPreset.standardFields() : preset.withDefaultCoreLayout();
    }

    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public record Spec(String callsignId, String name, boolean defaultActivity,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
    }

    public enum Mode { REGULAR, CONTEST }

    public record RegularDefaults(String call, String freq, String band, String mode) { }

    public record Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                          Template template, boolean deleted, Candidates candidates, Defaults defaults,
                          Mode mode, RegularDefaults regularDefaults, ContestPreset contestPreset,
                          ContestPreset regularPreset,
                          @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> tags) {
        public Details {
            tags = tags == null ? List.of() : List.copyOf(tags);
        }

        public Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                       Template template, boolean deleted, Candidates candidates, Defaults defaults,
                       Mode mode, RegularDefaults regularDefaults, ContestPreset contestPreset,
                       ContestPreset regularPreset) {
            this(description, startsAt, endsAt, callsignSuffix, template, deleted, candidates, defaults,
                mode, regularDefaults, contestPreset, regularPreset, null);
        }
        public Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                       Template template, boolean deleted, Candidates candidates, Defaults defaults,
                       Mode mode, RegularDefaults regularDefaults, ContestPreset contestPreset) {
            this(description, startsAt, endsAt, callsignSuffix, template, deleted, candidates, defaults,
                mode, regularDefaults, contestPreset, null);
        }
        public Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                       Template template, boolean deleted, Candidates candidates, Defaults defaults) {
            this(description, startsAt, endsAt, callsignSuffix, template, deleted, candidates, defaults, null, null, null);
        }
        public Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                       Template template, boolean deleted, Candidates candidates) {
            this(description, startsAt, endsAt, callsignSuffix, template, deleted, candidates, null);
        }
        public Details(String description, Instant startsAt, Instant endsAt, String callsignSuffix,
                       Template template, boolean deleted) {
            this(description, startsAt, endsAt, callsignSuffix, template, deleted, null);
        }
        public static Details empty() {
            return new Details(null, null, null, null, Template.empty(), false, Candidates.empty());
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Template(@Schema(nullable = true) String myRig,
                           @Schema(nullable = true) String myAntenna,
                           @Schema(nullable = true) String myFeedline,
                           @Schema(nullable = true) String txPwr,
                           @Schema(nullable = true) String myCity,
                           @Schema(nullable = true) String myGridsquare) {
        public static Template empty() { return new Template(null, null, null, null, null, null); }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Defaults(@Schema(nullable = true) String rigs,
                           @Schema(nullable = true) String antennas,
                           @Schema(nullable = true) String feedlines,
                           @Schema(nullable = true) String powers,
                           @Schema(nullable = true) String cities,
                           @Schema(nullable = true) String gridsquares) {
        public static Defaults empty() { return new Defaults(null, null, null, null, null, null); }

        public static Defaults effective(Candidates candidates, Defaults selected) {
            var defaults = selected == null ? empty() : selected;
            return new Defaults(select(candidates.rigs(), defaults.rigs()),
                select(candidates.antennas(), defaults.antennas()),
                select(candidates.feedlines(), defaults.feedlines()),
                select(candidates.powers(), defaults.powers()),
                select(candidates.cities(), defaults.cities()),
                select(candidates.gridsquares(), defaults.gridsquares()));
        }

        private static String select(List<String> candidates, String selected) {
            if (candidates.size() == 1) { return candidates.getFirst(); }
            return selected != null && candidates.contains(selected) ? selected : null;
        }
    }

    public record Candidates(List<String> rigs, List<String> antennas, List<String> feedlines,
                             List<String> powers, List<String> cities, List<String> gridsquares) {
        public static Candidates empty() {
            return new Candidates(List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        }
        public static Candidates fromTemplate(Template template) {
            if (template == null) { return empty(); }
            return new Candidates(single(template.myRig()), single(template.myAntenna()),
                single(template.myFeedline()), single(template.txPwr()), single(template.myCity()),
                single(template.myGridsquare()));
        }
        private static List<String> single(String value) {
            return value == null ? List.of() : List.of(value);
        }
    }
}
