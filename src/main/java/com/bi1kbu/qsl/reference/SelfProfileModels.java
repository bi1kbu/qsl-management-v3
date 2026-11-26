package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class SelfProfileModels {
    private SelfProfileModels() { }
    public record Apply(String requestId, String subject, String reason) { }
    public record Decision(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision, String reason) { }
    public record Email(@JsonDeserialize(using = IntegerInput.class) Long version, String email) { }
    public record CandidateInput(@JsonDeserialize(using = IntegerInput.class) Long version, SharedProfile.Field field, String value) { }
    public record AddressInput(@JsonDeserialize(using = IntegerInput.class) Long version, String recipient, String country, String address,
                               String postalCode, String phone, String email, String instructions) { }
    public record SettingsInput(@JsonDeserialize(using = IntegerInput.class) Long version, String reviewEmail) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Settings(Long version, String reviewEmail, boolean auditPending) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PublicSettings(String reviewEmail, boolean configured) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ClaimView(String claimId, String subject, ProfileClaim.State state, Long version, String businessRevision,
                            String reason, Instant createdAt, Instant reviewedAt, String reviewReason, boolean auditPending,
                            boolean canMaintain, String reviewEmail, String mailSubject) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ReviewView(String claimId, String subject, ProfileClaim.State state, Long version, String businessRevision,
                             String username, Instant accountCreatedAt, String reason, Instant createdAt, String profileId,
                             String reviewedBy, Instant reviewedAt, String reviewReason, boolean auditPending) { }
    public record Page<T>(List<T> items, int page, int size, long total) { }
    public record Candidate(String id, SharedProfile.Field field, String value, boolean deleted) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Address(String id, String recipient, String country, String address, String postalCode, String phone,
                          String email, String instructions, boolean deleted) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Profile(String claimId, String subject, Long version, String email, List<Candidate> candidates,
                          List<Address> addresses, String defaultAddressId, boolean auditPending) {
        static Profile from(String claimId, SharedProfile profile) {
            var spec = profile.getSpec();
            return new Profile(claimId, spec.subject(), profile.getMetadata().getVersion(), spec.email(), spec.candidates().stream()
                .filter(value -> value.field() == SharedProfile.Field.QTH || value.field() == SharedProfile.Field.GRID)
                .map(value -> new Candidate(value.id(), value.field(), value.value(), value.deleted())).toList(), spec.addresses().stream()
                .map(value -> new Address(value.id(), value.recipient(), value.country(), value.address(), value.postalCode(),
                    value.phone(), value.email(), value.instructions(), value.deleted())).toList(), spec.defaultAddressId(), profile.getPendingAudit() != null);
        }
    }
}
