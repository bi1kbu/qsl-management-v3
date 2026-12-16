package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "PaperMailNotice",
    plural = "papermailnotices", singular = "papermailnotice")
public class PaperMailNotice extends AbstractExtension {
    private Spec spec;
    private State state;
    private String originSession;
    @Schema(nullable = true) private Instant startedAt;
    @Schema(nullable = true) private Instant finishedAt;
    @Schema(nullable = true) private String failure;
    private AuditEvent pendingAudit;
    public enum State { WAITING, STARTED, SUBMITTED_TO_SMTP, FAILED, UNKNOWN, SKIPPED }
    public record Spec(PaperMailEvent event, PaperMailSettings.Policy policy, String subject, String body,
                       @Schema(nullable = true) String receiptUrl, String createdBy, Instant createdAt, boolean test) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getOriginSession() { return originSession; }
    public void setOriginSession(String value) { originSession = value; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant value) { startedAt = value; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant value) { finishedAt = value; }
    public String getFailure() { return failure; }
    public void setFailure(String value) { failure = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public State visibleState() {
        // Reads share the send queue, so an observable STARTED has no active sender left.
        return state == State.STARTED ? State.UNKNOWN : state;
    }
}
