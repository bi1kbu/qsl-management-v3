package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.reference.ReferenceText;
import java.net.URI;
import java.time.Instant;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/** A separate reason and subscription prevent applicant-only secret links reaching the station. */
@Component
public class ApplicationStationMailGateway {
    public static final String REASON_TYPE = "qsl-application-auto-approved-station";
    private static final String API_VERSION = QslStorage.API_VERSION;
    private static final String KIND = "CardApplication";
    private final NotificationCenter center;
    private final NotificationReasonEmitter emitter;

    public ApplicationStationMailGateway(NotificationCenter center, NotificationReasonEmitter emitter) {
        this.center = center;
        this.emitter = emitter;
    }

    public Mono<String> subscribe(String applicationId, String email) {
        return Mono.defer(() -> {
            var subscriber = new Subscription.Subscriber();
            subscriber.setName(UserIdentity.anonymousWithEmail(ReferenceText.email(email)).name());
            var interest = new Subscription.InterestReason();
            interest.setReasonType(REASON_TYPE);
            interest.setSubject(Subscription.ReasonSubject.builder()
                .apiVersion(API_VERSION).kind(KIND).name(applicationId).build());
            return center.subscribe(subscriber, interest).map(value -> value.getMetadata().getName());
        });
    }

    public Mono<ApplicationMailGateway.SubmissionResult> submit(Notice notice, UserIdentity author) {
        return Mono.defer(() -> {
            java.util.Objects.requireNonNull(author, "Notification author is required");
            return emitter.emit(REASON_TYPE, builder -> builder.author(author)
                .subject(Reason.Subject.builder().apiVersion(API_VERSION).kind(KIND).name(notice.applicationId())
                    .title(notice.type().text() + "：已自动批准")
                    .url(notice.reviewUrl().toASCIIString()).build())
                .attribute("stationCallsign", notice.stationCallsign())
                .attribute("recipientCallsign", notice.recipientCallsign())
                .attribute("applicationType", notice.type().text())
                .attribute("approvedAt", notice.approvedAt().toString())
                .attribute("reviewUrl", notice.reviewUrl().toASCIIString()));
        }).thenReturn(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);
    }

    public record Notice(String applicationId, String stationCallsign, String recipientCallsign,
                         ApplicationMailGateway.ApplicationType type, Instant approvedAt, URI reviewUrl) { }
}
