package com.bi1kbu.qsl.audit;

import java.time.Instant;

/** List metadata only; field values are fetched with current authorization when expanded. */
public record AuditEntrySummary(String shardName, int entryIndex, String id, Instant occurredAt,
                                Instant recordedAt, String actor, String callsignId, String resource,
                                String objectId, String action, int changeCount) {
    static AuditEntrySummary from(DailyAudit day, int index) {
        var event = day.getSpec().entries().get(index);
        return new AuditEntrySummary(day.getMetadata().getName(), index, event.id(), event.occurredAt(),
            event.recordedAt(), event.actor(), event.callsignId(), event.resource(), event.objectId(),
            event.action(), event.changes().size());
    }
}
