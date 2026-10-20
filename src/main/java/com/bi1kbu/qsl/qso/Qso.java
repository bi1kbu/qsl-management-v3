package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "Qso",
    plural = "qsos", singular = "qso")
public class Qso extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private AuditEvent pendingAudit;

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public String getCreationDigest() {
        return creationDigest;
    }

    public void setCreationDigest(String creationDigest) {
        this.creationDigest = creationDigest;
    }

    public AuditEvent getPendingAudit() {
        return pendingAudit;
    }

    public void setPendingAudit(AuditEvent pendingAudit) {
        this.pendingAudit = pendingAudit;
    }

    public record Spec(String callsignId, String activityId, QsoFields fields,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) {
    }
}
