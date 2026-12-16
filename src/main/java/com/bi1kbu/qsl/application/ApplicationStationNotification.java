package com.bi1kbu.qsl.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** The one station notice planned with an automatic approval; it is never recovered or resent. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApplicationStationNotification(String eventId, @Schema(nullable = true) String recipientEmail,
                                             Instant approvedAt, State state,
                                             @Schema(nullable = true) Instant startedAt,
                                             @Schema(nullable = true) Instant finishedAt,
                                             @Schema(nullable = true) String failure) {
    public enum State { WAITING_BUSINESS, STARTED, SUBMITTED_TO_HALO, FAILED, SKIPPED }

    ApplicationStationNotification started(Instant at) {
        return new ApplicationStationNotification(eventId, recipientEmail, approvedAt, State.STARTED, at, null, null);
    }

    ApplicationStationNotification finished(State result, Instant at, String reason) {
        return new ApplicationStationNotification(eventId, recipientEmail, approvedAt, result, startedAt, at, reason);
    }
}
