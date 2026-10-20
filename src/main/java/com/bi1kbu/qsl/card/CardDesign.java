package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "CardDesign",
    plural = "carddesigns", singular = "carddesign")
public class CardDesign extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private CardImage image;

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

    public record Spec(String callsignId, String name, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt) {
    }
}
