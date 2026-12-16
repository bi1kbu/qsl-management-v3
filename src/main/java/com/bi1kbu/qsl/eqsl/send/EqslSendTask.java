package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplate;
import com.bi1kbu.qsl.eqsl.template.EqslTemplate;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "EqslSendTask", plural = "eqslsendtasks", singular = "eqslsendtask")
public class EqslSendTask extends AbstractExtension {
    public enum State { DRAFT, RUNNING, PAUSED, COMPLETED, CANCELLED }
    public enum Kind { BUILD, SEND, LEGACY }
    public record Plan(int number, EqslCard.QsoSnapshot qso, EqslTemplate.Snapshot imageTemplate,
                       @JsonInclude(JsonInclude.Include.NON_NULL) EqslMailTemplate.Snapshot mailTemplate,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String recipientAddress,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String subject,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String body,
                       List<String> missingFields, String existingCardId, EqslCard.Snapshot existingSnapshot,
                       boolean confirmDuplicateRisk) {
        public Plan { missingFields = List.copyOf(missingFields); }
    }
    public record Spec(String callsignId, String requestDigest, List<Plan> plan, String createdBy, Instant createdAt) {
        public Spec { plan = List.copyOf(plan); }
    }
    private Spec spec;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Kind taskType;
    private State state = State.DRAFT;
    private String businessRevision;
    private String runner;
    private Instant runnerIdentity;
    private Instant confirmedAt;
    private String session;
    private String reason;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<Integer> selectedItemNumbers;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public Kind getTaskType() { return taskType; }
    public void setTaskType(Kind value) { taskType = value; }
    public Kind kind() { return taskType == null ? Kind.LEGACY : taskType; }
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
    public List<Integer> getSelectedItemNumbers() { return selectedItemNumbers; }
    public void setSelectedItemNumbers(List<Integer> value) { selectedItemNumbers = value == null ? null : List.copyOf(value); }
    public boolean includesItem(int number) { return selectedItemNumbers == null || selectedItemNumbers.contains(number); }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public List<CardImage> imagesForRetention() {
        return spec.plan().stream().flatMap(plan -> plan.existingSnapshot() == null
            ? java.util.stream.Stream.of(plan.imageTemplate().image())
            : java.util.stream.Stream.of(plan.imageTemplate().image(), plan.existingSnapshot().png().image()))
            .distinct().toList();
    }
}
