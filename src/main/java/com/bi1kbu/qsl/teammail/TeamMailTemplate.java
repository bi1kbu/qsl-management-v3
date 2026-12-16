package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "TeamMailTemplate",
    plural = "teammailtemplates", singular = "teammailtemplate")
public class TeamMailTemplate extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private String businessRevision;
    private AuditEvent pendingAudit;
    public record Spec(String name, String subject, String body, boolean enabled,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
