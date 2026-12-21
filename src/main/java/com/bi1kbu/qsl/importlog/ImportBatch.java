package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "ImportBatch",
    plural = "importbatches", singular = "importbatch")
public class ImportBatch extends AbstractExtension {
    private Spec spec;
    private ImportFormat format;
    private State state = State.DRAFT;
    private String activityId;
    private String sourceLabel;
    private String sourceLibrary;
    private String sourceIdField;
    private String structuredDigest;
    private String runner;
    private Instant runnerIdentity;
    private Instant confirmedAt;
    private String session;
    private String reason;
    private boolean prepared;
    private boolean deriveBands;
    private int total;
    private List<AdifDocument.Field> headerFields = List.of();
    private List<AdifDocument.Definition> definitions = List.of();
    private AuditEvent pendingAudit;

    public enum State { UPLOADING, DRAFT, PREPARING, RUNNING, PAUSED, COMPLETED }
    public record Spec(String callsignId,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String attachmentName, String sha256, String filename,
                       String createdBy, Instant createdAt) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public ImportFormat getFormat() { return format; }
    public void setFormat(ImportFormat value) { format = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getActivityId() { return activityId; }
    public void setActivityId(String value) { activityId = value; }
    public String getSourceLabel() { return sourceLabel; }
    public void setSourceLabel(String value) { sourceLabel = value; }
    public String getSourceLibrary() { return sourceLibrary; }
    public void setSourceLibrary(String value) { sourceLibrary = value; }
    public String getSourceIdField() { return sourceIdField; }
    public void setSourceIdField(String value) { sourceIdField = value; }
    public String getStructuredDigest() { return structuredDigest; }
    public void setStructuredDigest(String value) { structuredDigest = value; }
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
    public boolean getPrepared() { return prepared; }
    public void setPrepared(boolean value) { prepared = value; }
    public boolean getDeriveBands() { return deriveBands; }
    public void setDeriveBands(boolean value) { deriveBands = value; }
    public int getTotal() { return total; }
    public void setTotal(int value) { total = value; }
    public List<AdifDocument.Field> getHeaderFields() { return headerFields; }
    public void setHeaderFields(List<AdifDocument.Field> value) { headerFields = List.copyOf(value); }
    public List<AdifDocument.Definition> getDefinitions() { return definitions; }
    public void setDefinitions(List<AdifDocument.Definition> value) { definitions = List.copyOf(value); }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
}
