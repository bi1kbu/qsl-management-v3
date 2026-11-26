package com.bi1kbu.qsl.invitation;

import java.time.Instant;
import java.util.List;
import com.bi1kbu.qsl.api.IntegerInput;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class InvitationModels {
    private InvitationModels() { }
    public record Issue(String requestId, String token) { }
    public record Revision(@JsonDeserialize(using = IntegerInput.class) Long version, String businessRevision) { }
    public record Validity(Instant createdAt, Instant expiresAt) { }
    public record View(String id, Long version, String businessRevision, String state, Instant createdAt,
                       Instant expiresAt, String usedBy, Instant usedAt, String reason, boolean auditPending) { }
    public record Listing(boolean eligible, List<View> items, int page, int size, long total, long activeCount, int maxActive,
                          String unavailableReason) { }
    public record Register(String requestId, String token, InvitationSignUpData registration) { }
    public record Check(String requestId, String token) { }
    public record Result(String requestId, InvitationRegistration.State state, String username,
                         boolean userCreated, boolean currentAccountMatches, String reason) { }
}
