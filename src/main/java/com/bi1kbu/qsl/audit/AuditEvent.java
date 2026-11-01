package com.bi1kbu.qsl.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/** One business action; its identity is retained across delivery retries. */
public record AuditEvent(String id, Instant occurredAt, String actor, String callsignId,
                         String resource, String objectId, String action, List<Change> changes, Instant recordedAt) {
    public AuditEvent {
        changes = List.copyOf(changes);
    }

    public AuditEvent(String id, Instant occurredAt, String actor, String callsignId,
                      String resource, String objectId, String action, List<Change> changes) {
        this(id, occurredAt, actor, callsignId, resource, objectId, action, changes, null);
    }

    public AuditEvent withRecordedAt(Instant at) {
        return new AuditEvent(id, occurredAt, actor, callsignId, resource, objectId, action, changes, at);
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Change(String field, @Schema(nullable = true) String before,
                         @Schema(nullable = true) String after) {
    }
}
