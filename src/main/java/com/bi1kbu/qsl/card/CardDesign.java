package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "CardDesign",
    plural = "carddesigns", singular = "carddesign")
public class CardDesign extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private CardImage image;
    private List<CardImage> retainedImages = new ArrayList<>();
    private String creationDigest;
    private String businessRevision;

    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String businessRevision) { this.businessRevision = businessRevision; }

    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public List<CardImage> getRetainedImages() { return retainedImages; }
    public void setRetainedImages(List<CardImage> retainedImages) {
        this.retainedImages = retainedImages == null ? new ArrayList<>() : new ArrayList<>(retainedImages);
    }
    public List<CardImage> imagesForRetention() {
        var result = new ArrayList<CardImage>();
        if (image != null) { result.add(image); }
        if (retainedImages != null) {
            for (var retained : retainedImages) {
                if (retained != null && !result.contains(retained)) { result.add(retained); }
            }
        }
        return List.copyOf(result);
    }
    public void retainCurrentImage() {
        if (image != null && (retainedImages == null || !retainedImages.contains(image))) {
            if (retainedImages == null) { retainedImages = new ArrayList<>(); }
            retainedImages.add(image);
        }
    }

    public CardImage getImage() {
        return image;
    }

    public void setImage(CardImage image) {
        this.image = image;
    }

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

    public enum Purpose { QSL, EYEBALL, BOTH }

    public record Spec(String callsignId, String name, Purpose purpose, String designVersion,
                       Boolean enabled, Boolean deleted, Long qsoCapacity,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
        public Spec(String callsignId, String name, Purpose purpose, String designVersion,
                    Boolean enabled, Boolean deleted, String createdBy, Instant createdAt,
                    String updatedBy, Instant updatedAt) {
            this(callsignId, name, purpose, designVersion, enabled, deleted, null,
                createdBy, createdAt, updatedBy, updatedAt);
        }
        public Spec(String callsignId, String name, String createdBy, Instant createdAt,
                    String updatedBy, Instant updatedAt) {
            this(callsignId, name, null, null, null, null, null,
                createdBy, createdAt, updatedBy, updatedAt);
        }
        public Purpose effectivePurpose() { return purpose == null ? Purpose.QSL : purpose; }
        public long effectiveQsoCapacity() { return qsoCapacity == null ? 1 : qsoCapacity; }
        public boolean isEnabled() { return enabled == null || enabled; }
        public boolean isDeleted() { return Boolean.TRUE.equals(deleted); }
    }
}
