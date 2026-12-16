package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "TeamMailMessage",
    plural = "teammailmessages", singular = "teammailmessage")
public class TeamMailMessage extends AbstractExtension {
    private Spec spec;
    private State state;
    @Schema(nullable = true) private Instant startedAt;
    @Schema(nullable = true) private Instant finishedAt;
    @Schema(nullable = true) private String failure;
    private AuditEvent pendingAudit;
    public enum State { STARTED, SUBMITTED_TO_SMTP, FAILED, UNKNOWN }
    public record Spec(Account creator, String requestId, String requestDigest, String recipient,
                       String subject, String body, String senderAddress, String senderName, Instant createdAt) { }
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant value) { startedAt = value; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant value) { finishedAt = value; }
    public String getFailure() { return failure; }
    public void setFailure(String value) { failure = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    /** Reads share the send queue; an observable STARTED can no longer have an active attempt. */
    public State visibleState() { return state == State.STARTED ? State.UNKNOWN : state; }
}
