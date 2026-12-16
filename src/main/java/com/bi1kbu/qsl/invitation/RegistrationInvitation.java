package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "RegistrationInvitation",
    plural = "registrationinvitations", singular = "registrationinvitation")
public class RegistrationInvitation extends AbstractExtension {
    private Spec spec;
    private String businessRevision;
    private String registrationId;
    private Instant revokedAt;
    private String revokedReason;
    private String usedBy;
    private Instant usedAt;
    private Integer completedUses;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public String getBusinessRevision() { return businessRevision; }
    public void setBusinessRevision(String value) { businessRevision = value; }
    public String getRegistrationId() { return registrationId; }
    public void setRegistrationId(String value) { registrationId = value; }
    public Instant getRevokedAt() { return revokedAt; }
    public void setRevokedAt(Instant value) { revokedAt = value; }
    public String getRevokedReason() { return revokedReason; }
    public void setRevokedReason(String value) { revokedReason = value; }
    public String getUsedBy() { return usedBy; }
    public void setUsedBy(String value) { usedBy = value; }
    public Instant getUsedAt() { return usedAt; }
    public void setUsedAt(Instant value) { usedAt = value; }
    public Integer getCompletedUses() { return completedUses; }
    public void setCompletedUses(Integer value) { completedUses = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent value) { pendingAudit = value; }

    public int usedCount() {
        return completedUses == null ? (usedAt == null ? 0 : 1) : completedUses;
    }
    public boolean hasRemainingUses() { return usedCount() < spec.useLimit(); }

    public record Spec(Account sponsor, String tokenDigest, String issueRequestId, Instant createdAt,
                       Instant expiresAt, Integer maxUses) {
        public Spec(Account sponsor, String tokenDigest, String issueRequestId, Instant createdAt, Instant expiresAt) {
            this(sponsor, tokenDigest, issueRequestId, createdAt, expiresAt, null);
        }
        public int useLimit() { return maxUses == null ? 1 : maxUses; }
    }
}
