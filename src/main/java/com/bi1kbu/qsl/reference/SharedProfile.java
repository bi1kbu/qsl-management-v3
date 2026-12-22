package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "SharedProfile",
    plural = "sharedprofiles", singular = "sharedprofile")
public class SharedProfile extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private String creationDigest;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent event) { pendingAudit = event; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }

    public enum Field { RIG, ANTENNA, FEEDLINE, POWER, QTH, GRID }
    public enum ReceivingMethod { DIRECT, BURO, EQSL, NONE }

    public record Candidate(String id, Field field, String value, String modelId, String source,
                            boolean deleted, String createdBy, Instant createdAt,
                            String updatedBy, Instant updatedAt) { }

    public record Address(String id, String recipient, String country, String addressLine1, String addressLine2,
                          String postalCode, String phone, String email, String instructions,
                          String source, Instant verifiedAt, boolean deleted,
                          String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) { }

    public record Spec(String subject, String note, String email, boolean deleted,
                       List<Candidate> candidates, List<Address> addresses, String defaultAddressId,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt,
                       String phone, ReceivingMethod receivingMethod, String receivingBureauId) {
        public Spec {
            candidates = List.copyOf(candidates);
            addresses = List.copyOf(addresses);
        }

        public Spec(String subject, String note, String email, boolean deleted,
                    List<Candidate> candidates, List<Address> addresses, String defaultAddressId,
                    String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
            this(subject, note, email, deleted, candidates, addresses, defaultAddressId,
                createdBy, createdAt, updatedBy, updatedAt, null, null, null);
        }
    }
}
