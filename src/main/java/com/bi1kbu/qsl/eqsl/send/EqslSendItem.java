package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EqslSendItem", plural = "eqslsenditems", singular = "eqslsenditem")
public class EqslSendItem extends AbstractExtension {
    public enum State { WAITING, GENERATED, SENDING, ACCEPTED, FAILED, UNKNOWN, SKIPPED }
    public record Spec(String callsignId, String taskId, int number) { }
    private Spec spec;
    private State state = State.WAITING;
    private String cardId;
    private String attemptId;
    private String reason;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getCardId() { return cardId; }
    public void setCardId(String value) { cardId = value; }
    public String getAttemptId() { return attemptId; }
    public void setAttemptId(String value) { attemptId = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public boolean terminal() { return state == State.ACCEPTED || state == State.FAILED || state == State.UNKNOWN || state == State.SKIPPED; }
}
