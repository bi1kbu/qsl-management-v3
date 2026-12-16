package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CallsignGrant",
    plural = "callsigngrants", singular = "callsigngrant")
public class CallsignGrant extends AbstractExtension {
    private Spec spec;
    private String creationRequest;
    private String creationDigest;
    private AuditEvent pendingAudit;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec spec) { this.spec = spec; }
    public String getCreationRequest() { return creationRequest; }
    public void setCreationRequest(String creationRequest) { this.creationRequest = creationRequest; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public static String name(String callsignId, String username) {
        return "grant-" + RequestIdentity.digest(callsignId, username);
    }

    public enum Level {
        READ, OPERATE, MANAGE;

        public boolean operates() { return this != READ; }
        public boolean manages() { return this == MANAGE; }
    }

    public record Spec(String callsignId, String username, Instant accountCreatedAt, String roleRevision,
                       boolean active, Level p01, Level p02, Level p03,
                       String createdBy, Instant createdAt, String updatedBy, Instant updatedAt, long grantGeneration) {
        public Level level(PermissionNode node) {
            return switch (node) { case P01 -> p01; case P02 -> p02; case P03 -> p03; };
        }

        public Spec adjusted(boolean active, Level p01, Level p02, Level p03,
                             String actor, Instant at) {
            return new Spec(callsignId, username, accountCreatedAt, roleRevision, active, p01, p02, p03,
                createdBy, createdAt, actor, at, grantGeneration);
        }
    }
}
