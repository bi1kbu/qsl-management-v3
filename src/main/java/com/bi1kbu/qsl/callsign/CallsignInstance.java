package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.audit.AuditEvent;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

@GVK(group = QslStorage.GROUP, version = "v1alpha1", kind = "CallsignInstance",
    plural = "callsigninstances", singular = "callsigninstance")
public class CallsignInstance extends AbstractExtension {
    private Spec spec;
    private CallsignProfile profile;
    private String creationDigest;
    @Schema(nullable = true)
    private Boolean createdBySuperuser;
    @Schema(nullable = true)
    private Boolean gridMapEnabled;
    private AuditEvent pendingAudit;
    @Schema(nullable = true)
    private Long receivedSequenceFloor;

    /** Previously allocated numbers remain unavailable even when no surviving item uses them. */
    public Long getReceivedSequenceFloor() { return receivedSequenceFloor; }
    public void setReceivedSequenceFloor(Long value) { receivedSequenceFloor = value; }

    public CallsignProfile getProfile() { return profile; }
    public void setProfile(CallsignProfile profile) { this.profile = profile; }
    public String getCreationDigest() { return creationDigest; }
    public void setCreationDigest(String creationDigest) { this.creationDigest = creationDigest; }
    public Boolean getCreatedBySuperuser() { return createdBySuperuser; }
    public void setCreatedBySuperuser(Boolean value) { createdBySuperuser = value; }
    public Boolean getGridMapEnabled() { return gridMapEnabled; }
    public void setGridMapEnabled(Boolean value) { gridMapEnabled = value; }
    public AuditEvent getPendingAudit() { return pendingAudit; }
    public void setPendingAudit(AuditEvent pendingAudit) { this.pendingAudit = pendingAudit; }

    public Spec getSpec() {
        return spec;
    }

    public void setSpec(Spec spec) {
        this.spec = spec;
    }

    public record Spec(String callsign, String ownerUsername, String defaultActivityId,
                       boolean ready, boolean blocked, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt, Instant ownerAccountCreatedAt, long grantGeneration) {
        public Spec completed() {
            return new Spec(callsign, ownerUsername, defaultActivityId, true, blocked,
                createdBy, createdAt, updatedBy, updatedAt, ownerAccountCreatedAt, grantGeneration);
        }
    }
}
