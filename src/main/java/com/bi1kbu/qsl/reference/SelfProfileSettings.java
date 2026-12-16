package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "SelfProfileSettings", plural = "selfprofilesettings", singular = "selfprofilesetting")
public class SelfProfileSettings extends AbstractExtension {
    public static final String NAME = "self-profile-settings";
    public record Spec(String reviewEmail, String updatedBy, Instant updatedAt) { }
    private Spec spec;
    private AuditEvent pendingAudit;
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
