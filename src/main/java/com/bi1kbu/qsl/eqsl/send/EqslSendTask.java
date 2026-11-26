package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "EqslSendTask", plural = "eqslsendtasks", singular = "eqslsendtask")
public class EqslSendTask extends AbstractExtension {
    public enum State { DRAFT, RUNNING, PAUSED, COMPLETED }
    public record Plan(int number, EqslCard.QsoSnapshot qso, EqslTemplate.Snapshot imageTemplate,
                       EqslMailTemplate.Snapshot mailTemplate, String recipientAddress, String subject, String body,
                       List<String> missingFields, String existingCardId, EqslCard.Snapshot existingSnapshot,
                       boolean confirmDuplicateRisk) {
        public Plan { missingFields = List.copyOf(missingFields); }
    }
    public record Spec(String callsignId, String requestDigest, List<Plan> plan, String createdBy, Instant createdAt) {
        public Spec { plan = List.copyOf(plan); }
    }
    private Spec spec;
    private State state = State.DRAFT;
    private String businessRevision;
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
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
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

    public List<CardImage> imagesForRetention() {
        return spec.plan().stream().flatMap(plan -> plan.existingSnapshot() == null
            ? java.util.stream.Stream.of(plan.imageTemplate().image())
            : java.util.stream.Stream.of(plan.imageTemplate().image(), plan.existingSnapshot().png().image()))
            .distinct().toList();
    }
}
