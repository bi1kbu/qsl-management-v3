package com.bi1kbu.qsl.bulkfill;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.qso.QsoFields;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "QsoFillTask",
    plural = "qsofilltasks", singular = "qsofilltask")
public class FillTask extends AbstractExtension {
    public enum State { PREPARING, DRAFT, RUNNING, PAUSED, COMPLETED }
    public enum ScopeKind { IMPORT_BATCH, ACTIVITY, SELECTED }
    public record Scope(ScopeKind kind, String batchId, String activityId, List<String> qsoIds) { }
    public record Spec(String callsignId, String requestDigest, Scope scope, QsoFields patch,
                       String evidence, boolean confirmFrequencyConflict, List<String> targetIds,
                       String createdBy, Instant createdAt) { }

    private Spec spec;
    private State state = State.PREPARING;
    private String runner;
    private Instant runnerIdentity;
    private Instant confirmedAt;
    private String session;
    private String reason;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getRunner() { return runner; }
    public void setRunner(String value) { runner = value; }
    public Instant getRunnerIdentity() { return runnerIdentity; }
    public void setRunnerIdentity(Instant value) { runnerIdentity = value; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant value) { confirmedAt = value; }
    public String getSession() { return session; }
    public void setSession(String value) { session = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
