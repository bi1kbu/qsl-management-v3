package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class BureauModels {
    private BureauModels() { }

    public record Input(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                        String name, String country, String recipient, String addressLine1, String addressLine2,
                        String postalCode, String serviceArea, String phone, String email,
                        String instructions, Instant verifiedAt, Boolean enabled) { }

    public record State(@JsonDeserialize(using = IntegerInput.class) Long version,
                        boolean deleted) { }

    public record Page(List<View> items, int page, int size, long total, boolean canManage) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String id, long version, String name, String country, String recipient,
                       String addressLine1, String addressLine2, String postalCode, String serviceArea, String phone,
                       String email, String instructions, Instant verifiedAt, boolean enabled,
                       boolean deleted, String createdBy, Instant createdAt, String updatedBy,
                       Instant updatedAt, boolean auditPending, boolean canManage) {
        static View from(Bureau value, boolean canManage) {
            var s = value.getSpec();
            return new View(value.getMetadata().getName(), value.getMetadata().getVersion(), s.name(),
                s.country(), s.recipient(), s.addressLine1(), s.addressLine2(), s.postalCode(), s.serviceArea(), s.phone(),
                s.email(), s.instructions(), s.verifiedAt(), s.enabled(), s.deleted(), s.createdBy(),
                s.createdAt(), s.updatedBy(), s.updatedAt(), value.getPendingAudit() != null, canManage);
        }
    }
}
