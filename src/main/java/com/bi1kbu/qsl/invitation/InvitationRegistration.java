package com.bi1kbu.qsl.invitation;

import java.time.Instant;
import run.halo.app.extension.AbstractExtension;
import run.halo.app.extension.GVK;

/** Registration identity never contains a password, verification code, or bearer invitation. */
@GVK(group = "qsl.halo.run", version = "v1alpha1", kind = "InvitationRegistration",
    plural = "invitationregistrations", singular = "invitationregistration")
public class InvitationRegistration extends AbstractExtension {
    public enum State { STARTED, COMPLETED, FAILED, UNKNOWN }
    private Spec spec;
    private State state;
    private Instant completedAt;
    private Instant userCreatedAt;
    private String reason;

    public Spec getSpec() { return spec; }
    public void setSpec(Spec value) { spec = value; }
    public State getState() { return state; }
    public void setState(State value) { state = value; }
    public Instant getCompletedAt() { return completedAt; }
    public void setCompletedAt(Instant value) { completedAt = value; }
    public Instant getUserCreatedAt() { return userCreatedAt; }
    public void setUserCreatedAt(Instant value) { userCreatedAt = value; }
    public String getReason() { return reason; }
    public void setReason(String value) { reason = value; }

    public record Spec(String invitationId, String requestId, String username, String inputDigest,
                       Instant startedAt) { }
}
