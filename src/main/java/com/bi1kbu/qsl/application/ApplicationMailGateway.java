package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.InputText;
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

/** Adapts application notices to Halo; completion confirms event submission, not email delivery. */
@Component
public class ApplicationMailGateway {
    public static final String REASON_TYPE = "qsl-application-status";
    private static final String APPLICATION_API_VERSION = QslStorage.API_VERSION;
    private static final String APPLICATION_KIND = "CardApplication";

    private final NotificationCenter notificationCenter;
    private final NotificationReasonEmitter reasonEmitter;

    public ApplicationMailGateway(NotificationCenter notificationCenter,
                                  NotificationReasonEmitter reasonEmitter) {
        this.notificationCenter = notificationCenter;
        this.reasonEmitter = reasonEmitter;
    }

    // Only the initial application action calls this. Calling it again would replace a subscription
    // and could undo a recipient's later unsubscribe; the caller owns that lifecycle and persistence.
    public Mono<SubscriptionIdentity> subscribeNewApplication(String applicationId, String email) {
        return Mono.defer(() -> {
            String subjectName = InputText.required(applicationId, "申请编号", 253);
            String recipientEmail = ReferenceText.email(email);
            if (recipientEmail == null) {
                throw InputText.invalid("通知邮箱不能为空");
            }
            var subscriber = new Subscription.Subscriber();
            subscriber.setName(UserIdentity.anonymousWithEmail(recipientEmail).name());
            var interest = new Subscription.InterestReason();
            interest.setReasonType(REASON_TYPE);
            interest.setSubject(Subscription.ReasonSubject.builder()
                .apiVersion(APPLICATION_API_VERSION)
                .kind(APPLICATION_KIND)
                .name(subjectName)
                .build());
            return notificationCenter.subscribe(subscriber, interest)
                .map(subscription -> new SubscriptionIdentity(subscription.getMetadata().getName(),
                    subscription.getSpec().getSubscriber().getName()));
        });
    }

    public Mono<SubmissionResult> submit(Notice notice, UserIdentity author) {
        return Mono.defer(() -> {
            java.util.Objects.requireNonNull(author, "Notification author is required");
            return reasonEmitter.emit(REASON_TYPE, builder -> {
                builder
                    .author(author)
                    .subject(Reason.Subject.builder()
                        .apiVersion(APPLICATION_API_VERSION)
                        .kind(APPLICATION_KIND)
                        .name(notice.applicationId())
                        .title(notice.type().text() + "：" + notice.status().text())
                        .url(notice.progressUrl().toASCIIString())
                        .build())
                    .attribute("stationCallsign", notice.stationCallsign())
                    .attribute("recipientCallsign", notice.recipientCallsign())
                    .attribute("applicationType", notice.type().text())
                    .attribute("status", notice.status().text())
                    .attribute("occurredAt", notice.occurredAt().toString())
                    .attribute("progressUrl", notice.progressUrl().toASCIIString());
                if (notice.correction() != null) {
                    builder.attribute("correctionUrl", notice.correction().url().toASCIIString())
                        .attribute("deadline", notice.correction().deadline().toString())
                        .attribute("instructions", notice.correction().instructions());
                }
            });
        }).thenReturn(SubmissionResult.SUBMITTED_TO_HALO);
    }

    public record SubscriptionIdentity(String subscriptionName, String subscriberName) { }

    /** The caller supplies the application snapshot, server event time and server-built progress URL. */
    public record Notice(String applicationId, String stationCallsign, String recipientCallsign,
                         ApplicationType type, Status status, Instant occurredAt, URI progressUrl,
                         Correction correction) {
        public Notice {
            applicationId = InputText.required(applicationId, "申请编号", 253);
            requireHttpUrl(progressUrl, "申请进度链接");
            if (status == null) { throw InputText.invalid("须明确申请通知状态"); }
            if ((status == Status.CORRECTION_REQUIRED) != (correction != null)) {
                throw InputText.invalid("仅补正要求通知须提供补正链接、截止时间和要求");
            }
        }
    }

    public record Correction(URI url, Instant deadline, String instructions) {
        public Correction {
            requireHttpUrl(url, "申请补正链接");
            if (deadline == null) { throw InputText.invalid("补正通知须提供UTC截止时间"); }
            instructions = InputText.required(instructions, "补正要求", 2000);
        }
    }

    private static void requireHttpUrl(URI url, String label) {
        if (url == null || url.getHost() == null
            || !("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) {
            throw InputText.invalid(label + "须为绝对 HTTP 或 HTTPS 地址");
        }
    }

    public enum ApplicationType {
        ONLINE_EYEBALL("线上眼球换卡"),
        PHYSICAL_QSL("实体QSL卡申请");

        private final String text;

        ApplicationType(String text) { this.text = text; }

        public String text() { return text; }
    }

    public enum Status {
        ACCEPTED("已受理"),
        APPROVED("审核通过"),
        REJECTED("审核拒绝"),
        CORRECTION_REQUIRED("需要补正"),
        CORRECTION_EXPIRED("补正超期拒绝");

        private final String text;

        Status(String text) { this.text = text; }

        public String text() { return text; }
    }

    public enum SubmissionResult {
        SUBMITTED_TO_HALO
    }
}
