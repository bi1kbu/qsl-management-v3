package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EqslSendAttempt", plural = "eqslsendattempts", singular = "eqslsendattempt")
public class EqslSendAttempt extends AbstractExtension {
    public enum State { SENDING, ACCEPTED, FAILED, UNKNOWN }
    public record Spec(String callsignId, String cardId, String taskId, int itemNumber, EqslCard.Snapshot cardSnapshot,
                       EqslMailTemplate.Snapshot mailTemplate, String recipientAddress, String subject, String body,
                       String senderAddress, String senderDisplayName, String actor, Instant startedAt) { }
    private Spec spec;
    private State state = State.SENDING;
    private Instant completedAt;
    private Instant acceptedAt;
    private Integer smtpCode;
    private String reason;
    private boolean closeFailed;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant value) { completedAt = value; }
    public Instant getAcceptedAt() { return acceptedAt; }
    public void setAcceptedAt(Instant value) { acceptedAt = value; }
    public Integer getSmtpCode() { return smtpCode; }
    public void setSmtpCode(Integer value) { smtpCode = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }
    public boolean getCloseFailed() { return closeFailed; }
    public void setCloseFailed(boolean value) { closeFailed = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public List<CardImage> imagesForRetention() {
        return List.of(spec.cardSnapshot().template().image(), spec.cardSnapshot().png().image()).stream().distinct().toList();
    }
}
