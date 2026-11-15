package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.ReasonPayload;
import run.halo.app.notification.UserIdentity;

class ApplicationVerificationMailGatewayTest {
    private final NotificationCenter center = mock(NotificationCenter.class);
    private final NotificationReasonEmitter emitter = mock(NotificationReasonEmitter.class);
    private final ApplicationNotificationAuthor authors = mock(ApplicationNotificationAuthor.class);
    private final ApplicationVerificationMailGateway gateway = new ApplicationVerificationMailGateway(center, emitter, authors);
    private static final Instant EXPIRY = Instant.parse("2026-11-11T00:10:00Z");

    @BeforeEach
    void setup() {
        when(authors.resolve(org.mockito.ArgumentMatchers.anyString()))
            .thenAnswer(call -> Mono.just(UserIdentity.of("owner-" + call.getArgument(0))));
    }

    @Test
    void invalidOwnerPreventsBothSubscriptionAndCodeEmission() {
        var failure = new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "owner unavailable");
        when(authors.resolve("a")).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> gateway.submit("a", "BI1AAA", "visitor@example.invalid", "012345", EXPIRY).block())
            .isSameAs(failure);
        verifyNoInteractions(center, emitter);
    }

    @Test
    void submitsOnlyAfterTheAnonymousEmailSubscriptionIsSavedAndReturnsNoDeliveryClaim() {
        var saved = Sinks.<Subscription>one();
        when(center.subscribe(any(), any())).thenReturn(saved.asMono());
        List<ReasonPayload> payloads = capture();
        var result = gateway.submit("a", "BI1AAA", "visitor@example.invalid", "012345", EXPIRY).toFuture();
        verifyNoInteractions(emitter);
        saved.tryEmitValue(new Subscription());
        result.join();

        var subscriber = ArgumentCaptor.forClass(Subscription.Subscriber.class);
        var interest = ArgumentCaptor.forClass(Subscription.InterestReason.class);
        verify(center).subscribe(subscriber.capture(), interest.capture());
        assertThat(subscriber.getValue().getName()).isEqualTo("anonymousUser#visitor@example.invalid");
        assertThat(interest.getValue().getReasonType()).isEqualTo(ApplicationVerificationMailGateway.REASON_TYPE);
        assertThat(payloads).singleElement().satisfies(payload -> {
            ApplicationReasonSchemaAssertions.assertRequiredAuthor(payload.getAuthor());
            assertThat(payload.getAuthor()).isEqualTo(UserIdentity.of("owner-a"));
            assertThat(payload.getSubject().getName()).isEqualTo(interest.getValue().getSubject().getName());
            assertThat(payload.getAttributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "stationCallsign", "BI1AAA", "code", "012345", "expiresAt", EXPIRY.toString()));
        });
    }

    @Test
    void eachEmailAndInstanceHasAnIndependentSubjectSoCodesCannotReachAnotherSubscriber() {
        when(center.subscribe(any(), any())).thenReturn(Mono.just(new Subscription()));
        List<ReasonPayload> payloads = capture();
        gateway.submit("a", "BI1AAA", "first@example.invalid", "012345", EXPIRY).block();
        gateway.submit("a", "BI1AAA", "second@example.invalid", "012345", EXPIRY).block();
        gateway.submit("b", "BI1BBB", "first@example.invalid", "012345", EXPIRY).block();
        assertThat(payloads.stream().map(value -> value.getSubject().getName()).distinct()).hasSize(3);
    }

    @Test
    void emptyOrFailedSubscriptionNeverEmitsAnUnroutableCode() {
        when(center.subscribe(any(), any())).thenReturn(Mono.empty());
        assertThatThrownBy(() -> gateway.submit("a", "BI1AAA", "visitor@example.invalid", "012345", EXPIRY).block())
            .isInstanceOf(IllegalStateException.class);
        var failure = new IllegalStateException("storage unavailable");
        when(center.subscribe(any(), any())).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> gateway.submit("a", "BI1AAA", "visitor@example.invalid", "012345", EXPIRY).block())
            .isSameAs(failure);
        verifyNoInteractions(emitter);
    }

    private List<ReasonPayload> capture() {
        var values = new ArrayList<ReasonPayload>();
        when(emitter.emit(eq(ApplicationVerificationMailGateway.REASON_TYPE), any())).thenAnswer(call -> {
            Consumer<ReasonPayload.ReasonPayloadBuilder> callback = call.getArgument(1);
            var builder = ReasonPayload.builder();
            callback.accept(builder);
            values.add(builder.build());
            return Mono.empty();
        });
        return values;
    }
}
