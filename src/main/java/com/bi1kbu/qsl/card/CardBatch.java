package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "CardBatch",
    plural = "cardbatches", singular = "cardbatch")
public class CardBatch extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private String creationDigest;
    private String businessRevision;

    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String businessRevision) { this.businessRevision = businessRevision; }

    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }

    public AuditEvent getPendingAudit() {
        return pendingAudit;
    }

    public void setPendingAudit(AuditEvent pendingAudit) {
        this.pendingAudit = pendingAudit;
    }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public record Spec(String callsignId, String cardDesignId, String name, long totalQuantity,
                       long initialAvailable, Boolean enabled, Boolean deleted,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
        public Spec(String callsignId, String cardDesignId, String name, long totalQuantity,
                    long initialAvailable, String createdBy, Instant createdAt,
                    String updatedBy, Instant updatedAt) {
            this(callsignId, cardDesignId, name, totalQuantity, initialAvailable,
                null, null, createdBy, createdAt, updatedBy, updatedAt);
        }
        public boolean isEnabled() { return enabled == null || enabled; }
        public boolean isDeleted() { return Boolean.TRUE.equals(deleted); }
    }
}
