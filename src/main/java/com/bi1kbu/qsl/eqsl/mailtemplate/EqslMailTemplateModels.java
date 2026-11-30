package com.bi1kbu.qsl.eqsl.mailtemplate;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class EqslMailTemplateModels {
    private EqslMailTemplateModels() { }
    public record Create(String requestId, String name, Boolean enabled, String subject, String body) { }
    public record Update(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision,
                         String name, Boolean enabled, String subject, String body) { }
    public record Preview(String qsoId, String subject, String body) { }
    public record Draft(String name, Boolean enabled, String subject, String body) { }
    public record Rendered(String subject, String body, List<String> missingFields) { }
    public record Templates(List<View> items, int page, int size, long total) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, String callsignId, Long version, String businessRevision, String name,
                       boolean enabled, String subject, String body, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt, boolean auditPending) {
        static View from(EqslMailTemplate template) {
            var spec = template.getSpec();
            return new View(template.getMetadata().getName(), spec.callsignId(), template.getMetadata().getVersion(),
                template.getBusinessRevision(), spec.name(), spec.enabled(), spec.subject(), spec.body(),
                spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), template.getPendingAudit() != null);
        }
    }
}
