package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Explicit site-wide selection; absence leaves the initial target derived from creation facts. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "ApplicationSiteSettings",
    plural = "applicationsitesettings", singular = "applicationsitesetting")
public class ApplicationSiteSettings extends AbstractExtension {
    public static final String NAME = "application-site-settings";
    private Spec spec;
    private AuditEvent pendingAudit;
    private Boolean gridMapShowCallsigns;

    public record Spec(String defaultCallsignId, String updatedBy, Instant updatedAt) { }

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public Boolean getGridMapShowCallsigns() { return gridMapShowCallsigns; }
    public void setGridMapShowCallsigns(Boolean value) { gridMapShowCallsigns = value; }
}
