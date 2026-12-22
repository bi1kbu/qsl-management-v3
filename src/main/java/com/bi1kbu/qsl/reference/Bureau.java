package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "Bureau",
    plural = "bureaus", singular = "bureau")
public class Bureau extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private String creationDigest;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String value) { creationDigest = value; }

    public record Spec(String name, String country, String recipient, String addressLine1, String addressLine2,
                       String postalCode, String serviceArea, String phone, String email,
                       String instructions, Instant verifiedAt, boolean enabled, boolean deleted,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt) { }
}
