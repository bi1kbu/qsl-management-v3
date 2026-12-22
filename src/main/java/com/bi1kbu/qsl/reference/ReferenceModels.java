package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.eqsl.qrz.QrzProfileDetails;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class ReferenceModels {
    private ReferenceModels() { }
    public record Page<T>(List<T> items, int page, int size, long total) { }
    public record ContactFollowUp(String subject, String profileId, boolean deleted,
                                  boolean missingEmail, boolean missingAddress) { }
    public enum ContactFollowUpStatus { MISSING_PROFILE, MISSING_EMAIL, MISSING_ADDRESS, DELETED }
    public record BasicContactInput(String subject) { }
    public enum BasicContactStatus {
        CREATED, UPDATED, ALREADY_HAS_EMAIL, DELETED, AUDIT_PENDING,
        NOT_ELIGIBLE, QRZ_NOT_FOUND, NO_EMAIL, REVIEW_REQUIRED, WEB_SESSION_EXPIRED
    }
    public record BasicContactResult(BasicContactStatus status, String profileId, String email,
                                     QrzProfileDetails profile) {
        public BasicContactResult(BasicContactStatus status, String profileId, String email) {
            this(status, profileId, email, null);
        }
        static BasicContactResult skipped(BasicContactStatus status) {
            return new BasicContactResult(status, null, null);
        }
    }
    public record State(@JsonDeserialize(using = IntegerInput.class) Long version, boolean deleted) { }
    public record ProposalState(@JsonDeserialize(using = IntegerInput.class) Long version, boolean ignored) { }
    public record Link(@JsonDeserialize(using = IntegerInput.class) Long version, String modelId) { }
    public record BrandInput(@JsonDeserialize(using = IntegerInput.class) Long version, String name,
                             String chineseName) { }
    public record BrandView(String id, long version, String name, String chineseName, String label,
                            boolean auditPending) {
        static BrandView from(EquipmentBrand value) {
            var spec = value.getSpec();
            return new BrandView(value.getMetadata().getName(), value.getMetadata().getVersion(),
                spec.name(), spec.chineseName(), spec.label(), value.getPendingAudit() != null);
        }
    }
    public record ModelInput(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                             EquipmentModel.Category category, String brand, String model,
                             List<String> aliases, String ratedPower, String source, String chineseName) {
        public ModelInput(String requestId, Long version, EquipmentModel.Category category, String brand,
                          String model, List<String> aliases, String ratedPower, String source) {
            this(requestId, version, category, brand, model, aliases, ratedPower, source, null);
        }
    }
    public record ProfileInput(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                               String subject, String note, String email) { }
    public record CandidateInput(@JsonDeserialize(using = IntegerInput.class) Long version,
                                 SharedProfile.Field field, String value, String source) { }
    public record AddressInput(@JsonDeserialize(using = IntegerInput.class) Long version,
                               String recipient, String country, String addressLine1, String addressLine2,
                               String postalCode, String phone, String email, String instructions, String source,
                               Instant verifiedAt) { }
    public record CompleteContactInput(String requestId, String subject, String profileId, AddressInput address) { }
    public record DefaultAddress(@JsonDeserialize(using = IntegerInput.class) Long version, String addressId) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record EquipmentView(String id, long version, EquipmentModel.Category category,
                                 String brand, String chineseBrand, String model, List<String> aliases,
                                 String source, boolean deleted, String createdBy, Instant createdAt,
                                 String updatedBy, Instant updatedAt, boolean auditPending,
                                 String chineseName, String displayName) {
        public static EquipmentView from(EquipmentModel value, String chineseBrand) {
            var s = value.getSpec();
            return new EquipmentView(value.getMetadata().getName(), value.getMetadata().getVersion(),
                s.category(), s.brand(), chineseBrand, s.model(), s.aliases(), s.source(), s.deleted(),
                s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(), value.getPendingAudit() != null,
                s.chineseName(), s.displayName(chineseBrand));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ProposalView(String id, long version, EquipmentModel.Category category, String name,
                                EquipmentModel.Review status, String linkedModelId, String createdBy,
                                Instant createdAt, String updatedBy, Instant updatedAt, boolean auditPending) {
        public static ProposalView from(EquipmentModel value) {
            var s = value.getSpec();
            return new ProposalView(value.getMetadata().getName(), value.getMetadata().getVersion(),
                s.category(), s.originalName(), s.review(), s.linkedModelId(), s.createdBy(), s.createdAt(),
                s.updatedBy(), s.updatedAt(), value.getPendingAudit() != null);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ProfileView(String id, long version, String subject, String note, String email,
                               boolean deleted, List<SharedProfile.Candidate> candidates,
                               List<SharedProfile.Address> addresses, String defaultAddressId,
                               String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                               boolean auditPending, boolean claimed, boolean canDelete, boolean canRetryAudit,
                               String phone, SharedProfile.ReceivingMethod receivingMethod, String receivingBureauId) {
        public static ProfileView from(SharedProfile value, boolean claimed, boolean canDelete, boolean canRetryAudit) {
            var s = value.getSpec();
            return new ProfileView(value.getMetadata().getName(), value.getMetadata().getVersion(),
                s.subject(), s.note(), s.email(), s.deleted(), s.candidates(), s.addresses(),
                s.defaultAddressId(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt(),
                value.getPendingAudit() != null, claimed, canDelete, canRetryAudit,
                s.phone(), s.receivingMethod(), s.receivingBureauId());
        }
    }

    public record EquipmentInput(EquipmentModel.Category category, String value, boolean counterpart) { }
    public record Completion(String profileId, List<String> warnings) { }
    public record Suggestion(String id, String value, String source, String label) {
        public Suggestion(String id, String value, String source) { this(id, value, source, value); }
    }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Suggestions(String subject, boolean requiresSubject, List<Suggestion> items) { }
}
