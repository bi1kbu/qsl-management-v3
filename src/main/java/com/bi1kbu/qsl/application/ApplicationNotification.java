package com.bi1kbu.qsl.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/** A single business event's notification attempt. No state is a delivery receipt. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApplicationNotification(String eventId, String originSession, ApplicationMailGateway.Status status, Instant occurredAt,
                                      @Schema(nullable = true) String correctionId, State state,
                                      @Schema(nullable = true) Instant startedAt,
                                      @Schema(nullable = true) Instant finishedAt,
                                      @Schema(nullable = true) String failure) {
    public enum State { WAITING_BUSINESS, NOT_STARTED, STARTED, SUBMITTED_TO_HALO, FAILED, SKIPPED }

    ApplicationNotification ready() {
        return new ApplicationNotification(eventId, originSession, status, occurredAt, correctionId, State.NOT_STARTED, null, null, null);
    }

    ApplicationNotification started(Instant at) {
        return new ApplicationNotification(eventId, originSession, status, occurredAt, correctionId, State.STARTED, at, null, null);
    }

    ApplicationNotification finished(State result, Instant at, String reason) {
        return new ApplicationNotification(eventId, originSession, status, occurredAt, correctionId, result, startedAt, at, reason);
    }

    public enum SubscriptionState { NOT_STARTED, STARTED, SUBSCRIBED, FAILED }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Subscription(SubscriptionState state,
                               @Schema(nullable = true) Instant startedAt,
                               @Schema(nullable = true) Instant finishedAt,
                               @Schema(nullable = true) String failure) { }
}
