package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.ReasonPayload;
import run.halo.app.notification.UserIdentity;

class ApplicationStationMailGatewayTest {
    private final NotificationCenter center = mock(NotificationCenter.class);
    private final NotificationReasonEmitter emitter = mock(NotificationReasonEmitter.class);
    private final ApplicationStationMailGateway gateway = new ApplicationStationMailGateway(center, emitter);

    @Test
    void stationSubscriberUsesDistinctReasonAndCannotSubscribeToApplicantSecretLinks() {
        var subscription = new Subscription();
        subscription.setMetadata(RequestIdentity.metadata("station-subscription"));
        when(center.subscribe(any(), any())).thenReturn(Mono.just(subscription));
        assertThat(gateway.subscribe("application-a", "station@example.test").block()).isEqualTo("station-subscription");

        var subscriber = ArgumentCaptor.forClass(Subscription.Subscriber.class);
        var interest = ArgumentCaptor.forClass(Subscription.InterestReason.class);
        verify(center).subscribe(subscriber.capture(), interest.capture());
        assertThat(subscriber.getValue().getName()).isEqualTo("anonymousUser#station@example.test");
        assertThat(interest.getValue().getReasonType()).isEqualTo(ApplicationStationMailGateway.REASON_TYPE)
            .isNotEqualTo(ApplicationMailGateway.REASON_TYPE);
        assertThat(interest.getValue().getSubject().getApiVersion()).isEqualTo("qsl-management-v3.bi1kbu.com/v1alpha1");
        assertThat(interest.getValue().getSubject().getKind()).isEqualTo("CardApplication");
        assertThat(interest.getValue().getSubject().getName()).isEqualTo("application-a");
        verifyNoInteractions(emitter);
    }

    @ParameterizedTest
    @EnumSource(ApplicationMailGateway.ApplicationType.class)
    void emitsOnlyApprovalFactsAndAuthenticatedConsoleLink(ApplicationMailGateway.ApplicationType type) {
        var captured = new AtomicReference<ReasonPayload>();
        when(emitter.emit(eq(ApplicationStationMailGateway.REASON_TYPE), any())).thenAnswer(call -> {
            Consumer<ReasonPayload.ReasonPayloadBuilder> fill = call.getArgument(1);
            var builder = ReasonPayload.builder();
            fill.accept(builder);
            captured.set(builder.build());
            return Mono.empty();
        });
        var notice = notice(type);
        assertThat(gateway.submit(notice, UserIdentity.of("owner")).block())
            .isEqualTo(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);

        var payload = captured.get();
        assertThat(payload.getAuthor()).isEqualTo(UserIdentity.of("owner"));
        assertThat(payload.getSubject().getName()).isEqualTo("application-a");
        assertThat(payload.getSubject().getUrl()).isEqualTo(notice.reviewUrl().toString());
        assertThat(payload.getAttributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
            "stationCallsign", "BI1KBU/P", "recipientCallsign", "BG1ABC/QRP", "applicationType", type.text(),
            "approvedAt", "2026-12-07T10:00:00Z", "reviewUrl", notice.reviewUrl().toString()));
        verifyNoInteractions(center);
    }

    @Test
    void haloSubmissionErrorPropagatesForThePersistedOutcomeAndMissingAuthorNeverEmits() {
        var error = new IllegalStateException("halo-write");
        when(emitter.emit(eq(ApplicationStationMailGateway.REASON_TYPE), any())).thenReturn(Mono.error(error));
        assertThatThrownBy(() -> gateway.submit(notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL),
            UserIdentity.of("owner")).block()).isSameAs(error);
        assertThatThrownBy(() -> gateway.submit(notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL), null).block())
            .isInstanceOf(NullPointerException.class);
        verify(emitter).emit(eq(ApplicationStationMailGateway.REASON_TYPE), any());
    }

    private static ApplicationStationMailGateway.Notice notice(ApplicationMailGateway.ApplicationType type) {
        return new ApplicationStationMailGateway.Notice("application-a", "BI1KBU/P", "BG1ABC/QRP", type,
            Instant.parse("2026-12-07T10:00:00Z"), URI.create("https://radio.example/console/qsl-cards/applications/application-a?callsignId=scope"));
    }
}
