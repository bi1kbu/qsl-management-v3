package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.QslStorage;
import com.bi1kbu.qsl.api.RequestIdentity;
import java.time.Instant;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Reason;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.UserIdentity;

/** A requested verification message uses a separate subscription from application status notices. */
@Component
public class ApplicationVerificationMailGateway {
    public static final String REASON_TYPE = "qsl-application-email-verification";
    private final NotificationCenter center;
    private final NotificationReasonEmitter emitter;
    private final ApplicationNotificationAuthor authors;

    public ApplicationVerificationMailGateway(NotificationCenter center, NotificationReasonEmitter emitter,
                                              ApplicationNotificationAuthor authors) {
        this.center = center;
        this.emitter = emitter;
        this.authors = authors;
    }

    public Mono<Void> submit(String scope, String stationCallsign, String email, String code, Instant expiresAt) {
        return authors.resolve(scope).flatMap(author -> {
            var subscriber = new Subscription.Subscriber();
            subscriber.setName(UserIdentity.anonymousWithEmail(email).name());
            String subject = "application-email-" + RequestIdentity.digest(scope + "\u0000" + email);
            var interest = new Subscription.InterestReason();
            interest.setReasonType(REASON_TYPE);
            interest.setSubject(Subscription.ReasonSubject.builder().apiVersion(QslStorage.API_VERSION)
                .kind("ApplicationEmailVerification").name(subject).build());
            return center.subscribe(subscriber, interest)
                .switchIfEmpty(Mono.error(new IllegalStateException("邮箱验证订阅未返回保存结果")))
                .then(Mono.defer(() -> emitter.emit(REASON_TYPE, builder -> builder
                    .author(author)
                    .subject(Reason.Subject.builder().apiVersion(QslStorage.API_VERSION)
                        .kind("ApplicationEmailVerification").name(subject).title("卡片申请邮箱验证").build())
                    .attribute("stationCallsign", stationCallsign)
                    .attribute("code", code).attribute("expiresAt", expiresAt.toString()))));
        });
    }
}
