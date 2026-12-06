package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "ApplicationSettings",
    plural = "applicationsettings", singular = "applicationsetting")
public class ApplicationSettings extends AbstractExtension {
    private Spec spec;
    private AuditEvent pendingAudit;
    private Boolean publicQueryEnabled;

    public Boolean getPublicQueryEnabled() { return publicQueryEnabled; }
    public void setPublicQueryEnabled(Boolean value) { publicQueryEnabled = value; }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public record Spec(String callsignId, boolean eyeballEnabled, boolean qslEnabled,
                       int maxEyeballDesigns, String updatedBy, Instant updatedAt, boolean verifyEmailEnabled) { }

    public static String idFor(String callsignId) {
        return "application-settings-" + RequestIdentity.digest(callsignId);
    }
}
