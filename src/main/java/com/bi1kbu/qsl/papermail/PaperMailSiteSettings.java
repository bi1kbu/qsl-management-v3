package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "PaperMailSiteSettings",
    plural = "papermailsitesettings", singular = "papermailsitesettings")
public class PaperMailSiteSettings extends AbstractExtension {
    public static final String ID = "paper-mail-site-settings";
    private Spec spec;
    private AuditEvent pendingAudit;
    public record Spec(boolean autoEnabled, String updatedBy, Instant updatedAt) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
