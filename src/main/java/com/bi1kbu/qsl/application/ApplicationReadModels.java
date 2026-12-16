package com.bi1kbu.qsl.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

/** Staff projections deliberately exclude the visitor's access token and submission digest. */
public final class ApplicationReadModels {
    private ApplicationReadModels() { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Summary(String id, String callsignId, long version, CardApplication.Kind kind,
                          String stationCallsign, String call, Instant submittedAt, CardApplication.State state,
                          CardApplication.Route route, int selectionCount,
                          boolean preparationPending, boolean auditPending) {
        static Summary from(CardApplication value) {
            var spec = value.getSpec();
            return new Summary(value.getMetadata().getName(), spec.callsignId(), value.getMetadata().getVersion(),
                spec.kind(), spec.stationCallsign(), spec.call(), spec.submittedAt(), value.getState(),
                value.currentDelivery().route(), spec.selections().size(), value.getPreparationPending(),
                value.getPendingAudit() != null);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Detail(Summary summary, List<CardApplication.Selection> selections,
                         CardApplication.Delivery delivery, String email, String message,
                         CardApplication.Decision decision, CardApplication.Delivery originalDelivery,
                         List<CardApplication.Decision> decisions, List<ApplicationCorrectionModels.History> corrections,
                         Subscription notificationSubscription, List<Notification> notifications,
                         boolean publicAccessAvailable, String callSubject, StationNotification stationNotification) {
        public Detail {
            selections = List.copyOf(selections);
            corrections = List.copyOf(corrections);
            decisions = List.copyOf(decisions);
            notifications = List.copyOf(notifications);
        }

        static Detail from(CardApplication value) {
            var spec = value.getSpec();
            return new Detail(Summary.from(value), spec.selections(), value.currentDelivery(), spec.email(),
                spec.message(), value.currentDecision(), spec.delivery(), value.getDecisions(),
                value.getCorrections().stream().map(ApplicationCorrectionModels.History::from).toList(),
                Subscription.from(value.getNotificationSubscription()),
                value.getNotifications().stream().map(Notification::from).toList(), value.publicAccessAvailable(),
                value.getConfirmedCallSubject(), StationNotification.from(value.getStationNotification()));
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Subscription(ApplicationNotification.SubscriptionState state, Instant startedAt,
                               Instant finishedAt, String failure) {
        static Subscription from(ApplicationNotification.Subscription value) {
            return value == null ? null : new Subscription(value.state(), value.startedAt(), value.finishedAt(), value.failure());
        }
    }

    /** STARTED without a final result is unconfirmed; SUBMITTED_TO_HALO never means delivery. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Notification(ApplicationMailGateway.Status status, Instant occurredAt,
                               ApplicationNotification.State state, Instant startedAt, Instant finishedAt, String failure) {
        static Notification from(ApplicationNotification value) {
            return new Notification(value.status(), value.occurredAt(), value.state(), value.startedAt(), value.finishedAt(), value.failure());
        }
    }

    /** An intent has not called Halo; a started attempt without its result is unknown. Neither is retried. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record StationNotification(String recipientEmail, Instant approvedAt, String state,
                                      Instant startedAt, Instant finishedAt, String failure) {
        static StationNotification from(ApplicationStationNotification value) {
            if (value == null) { return null; }
            String state = switch (value.state()) {
                case WAITING_BUSINESS -> "NOT_STARTED";
                case STARTED -> "UNKNOWN";
                default -> value.state().name();
            };
            return new StationNotification(value.recipientEmail(), value.approvedAt(), state,
                value.startedAt(), value.finishedAt(), value.failure());
        }
    }

    public record Page(List<Summary> items, int page, int size, long total) {
        public Page { items = List.copyOf(items); }
    }
}
