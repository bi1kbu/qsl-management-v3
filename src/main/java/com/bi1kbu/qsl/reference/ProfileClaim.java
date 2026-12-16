package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "ProfileClaim", plural = "profileclaims", singular = "profileclaim")
public class ProfileClaim extends AbstractExtension {
    public enum State { PENDING, APPROVED, REJECTED, REVOKED }
    public record Spec(Account account, String subject, String requestDigest, String reason, Instant createdAt) { }
    public record DecisionReceipt(Long version, String businessRevision, State state, String reason, Account reviewer) { }
    private Spec spec;
    private State state = State.PENDING;
    private String profileId;
    private String businessRevision;
    private String reviewedBy;
    private Instant reviewedAt;
    private String reviewReason;
    private AuditEvent pendingAudit;
    private DecisionReceipt decisionReceipt;
    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public String getProfileId() { return profileId; }
    public void setProfileId(String value) { profileId = value; }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public String getReviewedBy() { return reviewedBy; }
    public void setReviewedBy(String value) { reviewedBy = value; }
    public Instant getReviewedAt() { return reviewedAt; }
    public void setReviewedAt(Instant value) { reviewedAt = value; }
    public String getReviewReason() { return reviewReason; }
    public void setReviewReason(String value) { reviewReason = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }
    public DecisionReceipt getDecisionReceipt() { return decisionReceipt; }
    public void setDecisionReceipt(DecisionReceipt value) { decisionReceipt = value; }
    /** An approval with pending audit reserves the subject, but does not grant self-service access. */
    public String activeSubject() { return state == State.APPROVED ? spec.subject() : null; }
}
