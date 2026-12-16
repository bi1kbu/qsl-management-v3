package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "BureauProposal",
    plural = "bureauproposals", singular = "bureauproposal")
public class BureauProposal extends AbstractExtension {
    public enum State { PENDING, APPROVING_NEW, APPROVED, REJECTED }

    public record Spec(String callsignId, String applicationId, BureauProposalModels.Details details,
                       Instant submittedAt, String submissionDigest) { }

    /** The original creation command survives failures and changes of the person continuing it. */
    public record Creation(String requestId, String actor, Instant accountCreatedAt,
                           BureauProposalModels.Details details, String bureauId, Instant decidedAt) { }

    public record Decision(String actor, Instant at, String reason) { }

    private Spec spec;
    private State state = State.PENDING;
    private Creation creation;
    private Decision decision;
    private String bureauId;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public Creation getCreation() { return creation; }
    public void setCreation(Creation value) { creation = value; }
    public Decision getDecision() { return decision; }
    public void setDecision(Decision value) { decision = value; }
    public String getBureauId() { return bureauId; }
    public void setBureauId(String value) { bureauId = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public static String idFor(String applicationId) {
        return "bureau-proposal-" + RequestIdentity.digest(
            InputText.required(applicationId, "申请编号", 253));
    }

    public static String idFor(String applicationId, String correctionId) {
        return "bureau-proposal-" + RequestIdentity.digest(
            InputText.required(applicationId, "申请编号", 253),
            InputText.required(correctionId, "补正编号", 128));
    }
}
