package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

public final class GrantModels {
    private GrantModels() { }

    public record Create(String requestId, String username, CallsignGrant.Level p01,
                         CallsignGrant.Level p02, CallsignGrant.Level p03) { }
    public record Edit(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version,
        Boolean active, CallsignGrant.Level p01, CallsignGrant.Level p02, CallsignGrant.Level p03) { }
    public record Revoke(
        @tools.jackson.databind.annotation.JsonDeserialize(using = IntegerInput.class) Long version) { }
    public record TargetRequest(String username) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Target(String username, String displayName, boolean eligible) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record GrantView(String grantId, String callsignId, String username, String displayName,
                            Long version, boolean active, CallsignGrant.Level p01,
                            CallsignGrant.Level p02, CallsignGrant.Level p03, boolean effective,
                            String inactiveReason, String createdBy, Instant createdAt,
                            String updatedBy, Instant updatedAt, boolean auditPending) { }
    public record Grants(List<GrantView> items, int page, int size, long total) { }
}
