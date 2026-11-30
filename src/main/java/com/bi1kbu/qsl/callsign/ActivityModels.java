package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ActivityModels {
    private ActivityModels() { }

    public record Input(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                        String name, String description, Instant startsAt, Instant endsAt,
                        String callsignSuffix, Activity.Template template, Activity.Candidates candidates,
                        Activity.Defaults defaults, Activity.Mode mode, Activity.RegularDefaults regularDefaults,
                        ContestPreset contestPreset, ContestPreset regularPreset, List<String> tags) {
        public Input(String requestId, Long version, String name, String description, Instant startsAt, Instant endsAt,
                     String callsignSuffix, Activity.Template template, Activity.Candidates candidates,
                     Activity.Defaults defaults, Activity.Mode mode, Activity.RegularDefaults regularDefaults,
                     ContestPreset contestPreset, ContestPreset regularPreset) {
            this(requestId, version, name, description, startsAt, endsAt, callsignSuffix, template,
                candidates, defaults, mode, regularDefaults, contestPreset, regularPreset, null);
        }
        public Input(String requestId, Long version, String name, String description, Instant startsAt, Instant endsAt,
                     String callsignSuffix, Activity.Template template, Activity.Candidates candidates,
                     Activity.Defaults defaults, Activity.Mode mode, Activity.RegularDefaults regularDefaults,
                     ContestPreset contestPreset) {
            this(requestId, version, name, description, startsAt, endsAt, callsignSuffix, template,
                candidates, defaults, mode, regularDefaults, contestPreset, null);
        }
        public Input(String requestId, Long version, String name, String description, Instant startsAt,
                     Instant endsAt, String callsignSuffix, Activity.Template template, Activity.Candidates candidates,
                     Activity.Defaults defaults) {
            this(requestId, version, name, description, startsAt, endsAt, callsignSuffix, template,
                candidates, defaults, null, null, null);
        }
        public Input(String requestId, Long version, String name, String description, Instant startsAt,
                     Instant endsAt, String callsignSuffix, Activity.Template template, Activity.Candidates candidates) {
            this(requestId, version, name, description, startsAt, endsAt, callsignSuffix, template, candidates, null);
        }
        public Input(String requestId, Long version, String name, String description, Instant startsAt,
                     Instant endsAt, String callsignSuffix, Activity.Template template) {
            this(requestId, version, name, description, startsAt, endsAt, callsignSuffix, template, null);
        }
    }

    public record State(@JsonDeserialize(using = IntegerInput.class) Long version, boolean deleted) { }

    public record Page(List<View> items, int page, int size, long total) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String callsignId, long version, String name, String description,
                       Instant startsAt, Instant endsAt, String callsignSuffix, Activity.Template template,
                       Activity.Candidates candidates, Activity.Defaults defaults,
                       boolean defaultActivity, boolean deleted, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt, boolean auditPending, Activity.Mode mode,
                       Activity.RegularDefaults regularDefaults, ContestPreset contestPreset,
                       ContestPreset regularPreset, List<String> tags) {
        public View(String id, String callsignId, long version, String name, String description,
                    Instant startsAt, Instant endsAt, String callsignSuffix, Activity.Template template,
                    boolean defaultActivity, boolean deleted, String createdBy, Instant createdAt,
                    String updatedBy, Instant updatedAt, boolean auditPending) {
            this(id, callsignId, version, name, description, startsAt, endsAt, callsignSuffix, template,
                Activity.Candidates.fromTemplate(template),
                Activity.Defaults.effective(Activity.Candidates.fromTemplate(template), null),
                defaultActivity, deleted, createdBy, createdAt, updatedBy, updatedAt, auditPending,
                Activity.Mode.REGULAR, null, null, ContestPreset.standardFields(), List.of());
        }
        public static View from(Activity value) {
            var s = value.getSpec();
            var d = value.details();
            var mode = value.effectiveMode();
            var candidates = d.candidates() == null
                ? Activity.Candidates.fromTemplate(d.template()) : d.candidates();
            return new View(value.getMetadata().getName(), s.callsignId(), value.getMetadata().getVersion(),
                s.name(), d.description(), d.startsAt(), d.endsAt(), d.callsignSuffix(), d.template(), candidates,
                Activity.Defaults.effective(candidates, d.defaults()),
                s.defaultActivity(), d.deleted(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(),
                value.getPendingAudit() != null, mode, d.regularDefaults(), d.contestPreset(),
                mode == Activity.Mode.REGULAR ? value.effectiveRegularPreset() : null, value.tags());
        }
    }
}
