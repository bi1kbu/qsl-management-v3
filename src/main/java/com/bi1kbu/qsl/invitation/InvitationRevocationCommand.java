package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Durable capture of one fixed account identity and revocation time boundary. */
@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "InvitationRevocationCommand",
    plural = "invitationrevocationcommands", singular = "invitationrevocationcommand")
public class InvitationRevocationCommand extends AbstractExtension {
    public enum Source { MANUAL, ACCOUNT_DISABLED, ACCOUNT_DELETED }
    public enum State { PENDING, FAILED, COMPLETED, ARCHIVED }
    private Spec spec;
    private State state;
    private Instant completedAt;
    private String error;
    private Account continuedBy;
    private AuditEvent pendingAudit;
    private AuditEvent sourcePendingAudit;
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant value) { completedAt = value; }
    public String getError() { return error; }
    public void setError(String value) { error = value; }
    public Account getContinuedBy() { return continuedBy; }
    public void setContinuedBy(Account value) { continuedBy = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public AuditEvent getSourcePendingAudit() { return sourcePendingAudit; }
    public void setSourcePendingAudit(AuditEvent value) { sourcePendingAudit = value; }
    public boolean active() { return state != State.ARCHIVED && (state != State.COMPLETED || pendingAudit != null); }

    public void archiveAfterRestore(String message) {
        if (pendingAudit != null) { sourcePendingAudit = pendingAudit; pendingAudit = null; }
        if (state == State.PENDING || state == State.FAILED) { state = State.ARCHIVED; }
        error = message;
    }
    public record Spec(Account account, Source source, String requestKey, String requestDigest, Instant cutoff,
                       String reason, Account actor, Instant createdAt) { }
}
