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
                        String callsignSuffix, Activity.Template template) { }

    public record State(@JsonDeserialize(using = IntegerInput.class) Long version, boolean deleted) { }

    public record Page(List<View> items, int page, int size, long total) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String callsignId, long version, String name, String description,
                       Instant startsAt, Instant endsAt, String callsignSuffix, Activity.Template template,
                       boolean defaultActivity, boolean deleted, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt, boolean auditPending) {
        public static View from(Activity value) {
            var s = value.getSpec();
            var d = value.details();
            return new View(value.getMetadata().getName(), s.callsignId(), value.getMetadata().getVersion(),
                s.name(), d.description(), d.startsAt(), d.endsAt(), d.callsignSuffix(), d.template(),
                s.defaultActivity(), d.deleted(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(),
                value.getPendingAudit() != null);
        }
    }
}
