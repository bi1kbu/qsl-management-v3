package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

public final class GovernanceModels {
    private GovernanceModels() { }

    public record TargetRequest(String username) { }
    public record OwnerChange(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        String username, Instant accountCreatedAt) { }
    public record BlockChange(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        Boolean blocked) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Target(String username, String displayName, Instant accountCreatedAt, boolean eligible) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(String callsignId, String callsign, String ownerUsername,
                       Instant ownerAccountCreatedAt, boolean ownerBindingRequired, boolean ready,
                       boolean blocked, Long version, String createdBy, Instant createdAt,
                       String updatedBy, Instant updatedAt, boolean auditPending) { }
    public record Instances(List<View> items) { }
}
