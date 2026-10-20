package com.bi1kbu.qsl.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/** One business action; its identity is retained across delivery retries. */
public record AuditEvent(String id, Instant occurredAt, String actor, String callsignId,
                         String resource, String objectId, String action, List<Change> changes) {
    public AuditEvent {
        changes = List.copyOf(changes);
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Change(String field, @Schema(nullable = true) String before,
                         @Schema(nullable = true) String after) {
    }
}
