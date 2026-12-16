package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.qso.SourceIdentity;
import java.util.List;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "ImportEntry",
    plural = "importentries", singular = "importentry")
public class ImportEntry extends AbstractExtension {
    private Spec spec;
    private State state;
    private String qsoId;
    private String error;
    private Instant attemptedAt;
    private SourceIdentity sourceIdentity;
    private List<AdifRetainedValues.Value> retainedValues;
    private ImportReviewModels.Decision decision;
    private AuditEvent pendingAudit;
    public enum State { READY, INVALID, IMPORTED, REVIEW, FAILED, MERGED, DUPLICATE, SKIPPED }
    public record Spec(String batchId, String callsignId, int number, AdifMapper.Mapping mapping) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getQsoId() { return qsoId; }
    public void setQsoId(String value) { qsoId = value; }
    public String getError() { return error; }
    public void setError(String value) { error = value; }
    public Instant getAttemptedAt() { return attemptedAt; }
    public void setAttemptedAt(Instant value) { attemptedAt = value; }
    public SourceIdentity getSourceIdentity() { return sourceIdentity; }
    public void setSourceIdentity(SourceIdentity value) { sourceIdentity = value; }
    public List<AdifRetainedValues.Value> getRetainedValues() { return retainedValues; }
    public void setRetainedValues(List<AdifRetainedValues.Value> value) { retainedValues = List.copyOf(value); }
    public ImportReviewModels.Decision getDecision() { return decision; }
    public void setDecision(ImportReviewModels.Decision value) { decision = value; }
    public boolean decisionPending() {
        return pendingAudit != null || decision != null && (state == State.READY || state == State.REVIEW || state == State.FAILED);
    }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
