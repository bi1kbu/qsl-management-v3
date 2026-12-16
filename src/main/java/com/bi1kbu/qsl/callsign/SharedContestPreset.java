package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "SharedContestPreset",
    plural = "sharedcontestpresets", singular = "sharedcontestpreset")
public class SharedContestPreset extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public record Spec(String name, ContestPreset preset, boolean archived, String createdBy,
                       Instant createdAt, String updatedBy, Instant updatedAt) { }
}
