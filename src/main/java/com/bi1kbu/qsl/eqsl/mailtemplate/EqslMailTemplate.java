package com.bi1kbu.qsl.eqsl.mailtemplate;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EqslMailTemplate",
    plural = "eqslmailtemplates", singular = "eqslmailtemplate")
public class EqslMailTemplate extends AbstractExtension {
    private Spec spec;
    private String creationDigest;
    private String businessRevision;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public record Spec(String callsignId, String name, boolean enabled, String subject, String body,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) { }
    @Schema(name = "EqslMailTemplateSnapshot")
    public record Snapshot(String templateId, String businessRevision, String name, String subject, String body) { }
}
