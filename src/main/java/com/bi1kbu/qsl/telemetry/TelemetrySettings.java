package com.bi1kbu.qsl.telemetry;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "TelemetrySettings",
    plural = "telemetrysettings", singular = "telemetrysetting")
public class TelemetrySettings extends AbstractExtension {
    public static final String NAME = "telemetry";
    public record Spec(String siteId, String registrationId, String credentialRef, String receiverUrl,
                       String siteUrl, boolean enabled, boolean included, long revision,
                       String updatedBy, Instant updatedAt) { }
    private Spec spec;
    private Integer consentProtocolVersion;
    public Integer getConsentProtocolVersion() { return consentProtocolVersion; }
    public void setConsentProtocolVersion(Integer version) { consentProtocolVersion = version; }
    public boolean requiresConsent() {
        return spec.enabled() && !Integer.valueOf(TelemetryModels.PROTOCOL_VERSION).equals(consentProtocolVersion);
    }
    private boolean participationPending;
    private boolean restoredIdentity;
    private TelemetryModels.RemoteState remoteState = TelemetryModels.RemoteState.UNKNOWN;
    private String scheduleTimeZone;
    private Instant nextScheduledAt;
    private String lastScheduledDate;
    private TelemetryModels.Report pendingReport;
    private TelemetryReportLog.Trigger pendingReportTrigger;
    private String reportToCancel;
    private boolean cancelQueuedReports;
    private TelemetryModels.Result lastResult = new TelemetryModels.Result("NONE",
        TelemetryModels.Outcome.NOT_ATTEMPTED, null, "尚未参与用户体验改善计划", null);
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public boolean getParticipationPending() { return participationPending; }
    public void setParticipationPending(boolean value) { participationPending = value; }
    public boolean getRestoredIdentity() { return restoredIdentity; }
    public void setRestoredIdentity(boolean value) { restoredIdentity = value; }
    public TelemetryModels.RemoteState getRemoteState() { return remoteState; }
    public void setRemoteState(TelemetryModels.RemoteState value) { remoteState = value; }
    public String getScheduleTimeZone() { return scheduleTimeZone; }
    public void setScheduleTimeZone(String value) { scheduleTimeZone = value; }
    public Instant getNextScheduledAt() { return nextScheduledAt; }
    public void setNextScheduledAt(Instant value) { nextScheduledAt = value; }
    public String getLastScheduledDate() { return lastScheduledDate; }
    public void setLastScheduledDate(String value) { lastScheduledDate = value; }
    public TelemetryModels.Report getPendingReport() { return pendingReport; }
    public void setPendingReport(TelemetryModels.Report value) { pendingReport = value; }
    public TelemetryReportLog.Trigger getPendingReportTrigger() { return pendingReportTrigger; }
    public void setPendingReportTrigger(TelemetryReportLog.Trigger value) { pendingReportTrigger = value; }
    public String getReportToCancel() { return reportToCancel; }
    public void setReportToCancel(String value) { reportToCancel = value; }
    public boolean getCancelQueuedReports() { return cancelQueuedReports; }
    public void setCancelQueuedReports(boolean value) { cancelQueuedReports = value; }
    public TelemetryModels.Result getLastResult() { return lastResult; }
    public void setLastResult(TelemetryModels.Result value) { lastResult = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
