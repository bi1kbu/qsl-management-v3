package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationStationNotification.State;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.notification.UserIdentity;
import tools.jackson.databind.json.JsonMapper;

class ApplicationStationNotificationServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationStationMailGateway gateway = mock(ApplicationStationMailGateway.class);
    private final ApplicationNotificationAuthor authors = mock(ApplicationNotificationAuthor.class);
    private final ExternalUrlSupplier urls = mock(ExternalUrlSupplier.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final List<CardApplication> writes = new ArrayList<>();
    private final List<ApplicationStationMailGateway.Notice> messages = new ArrayList<>();
    private ApplicationStationNotificationService service;
    private CardApplication stored;
    private Predicate<CardApplication> failWrite = ignored -> false;

    @BeforeEach
    void setup() throws Exception {
        operations.indexesReady();
        service = newService();
        when(urls.getRaw()).thenReturn(URI.create("https://radio.example/halo/").toURL());
        when(authors.resolve("scope-a")).thenReturn(Mono.just(UserIdentity.of("current-owner")));
        stored = new CardApplication();
        stored.setMetadata(RequestIdentity.metadata("application-a"));
        stored.getMetadata().setVersion(1L);
        stored.setProgressToken("private-progress-token");
        setKind(CardApplication.Kind.EYEBALL);
        when(client.fetch(eq(CardApplication.class), eq("application-a"))).thenAnswer(call -> Mono.fromSupplier(() -> copy(stored)));
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardApplication candidate = call.getArgument(0);
            if (failWrite.test(candidate)) { throw new IllegalStateException("private-write-error"); }
            assertThat(candidate.getMetadata().getVersion()).isEqualTo(stored.getMetadata().getVersion());
            stored = copy(candidate);
            stored.getMetadata().setVersion(stored.getMetadata().getVersion() + 1);
            writes.add(copy(stored));
            return copy(stored);
        }));
        when(gateway.subscribe(anyString(), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            assertThat(stored.getPendingAudit()).isNull();
            assertThat(stored.getStationNotification().state()).isEqualTo(State.STARTED);
            return "station-subscription";
        }));
        when(gateway.submit(any(), any())).thenAnswer(call -> Mono.fromSupplier(() -> {
            assertThat(stored.getStationNotification().state()).isEqualTo(State.STARTED);
            messages.add(call.getArgument(0));
            return ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO;
        }));
    }

    @ParameterizedTest
    @EnumSource(CardApplication.Kind.class)
    void savesRecipientWithApprovalThenNotifiesOnceAfterAuditWithoutApplicantSecrets(CardApplication.Kind kind) {
        setKind(kind);
        approve(true, " station@example.test ", false).block(TIMEOUT);

        assertThat(writes.getFirst().getPendingAudit().action()).isEqualTo("AUTO_APPROVE");
        assertThat(writes.getFirst().getStationNotification().state()).isEqualTo(State.WAITING_BUSINESS);
        assertThat(stored.getStationNotification().recipientEmail()).isEqualTo("station@example.test");
        assertThat(stored.getStationNotification().state()).isEqualTo(State.SUBMITTED_TO_HALO);
        assertThat(stored.getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(messages).hasSize(1);
        String module = kind == CardApplication.Kind.QSL ? "qsl-cards" : "qsl-eyeball";
        assertThat(messages.getFirst().reviewUrl().toString())
            .isEqualTo("https://radio.example/halo/console/" + module + "/applications/application-a?callsignId=scope-a");
        assertThat(JSON.writeValueAsString(messages.getFirst())).doesNotContain("private-", "applicant@example.test");
        service.complete(attempt -> Mono.just(copy(stored))).block(TIMEOUT);
        verify(gateway, times(1)).subscribe("application-a", "station@example.test");
        verify(gateway, times(1)).submit(any(), eq(UserIdentity.of("current-owner")));
    }

    @Test
    void staffCompletingApprovedCardsBeforeNotificationStillSendsTheApprovalReminderOnce() {
        service.complete(attempt -> operations.run(() -> {
            var value = copy(stored);
            value.decide(new CardApplication.Decision(CardApplication.State.APPROVED, "system:qsl-applications", NOW, null));
            value.setPendingAudit(new AuditEvent("auto-event", NOW, "system:qsl-applications", "scope-a",
                "applications", "application-a", "AUTO_APPROVE", List.of()));
            service.plan(value, true, "station@example.test", attempt);
            return operations.write(client.update(value)).flatMap(saved -> {
                saved.setPendingAudit(null);
                saved.setState(CardApplication.State.COMPLETED);
                return operations.write(client.update(saved));
            });
        })).block(TIMEOUT);

        assertThat(stored.getState()).isEqualTo(CardApplication.State.COMPLETED);
        assertThat(stored.getStationNotification().state()).isEqualTo(State.SUBMITTED_TO_HALO);
        newService().complete(attempt -> Mono.just(copy(stored))).block(TIMEOUT);
        verify(gateway, times(1)).subscribe("application-a", "station@example.test");
        verify(gateway, times(1)).submit(any(), any());
    }

    @Test
    void disabledOrMissingStationEmailIsExplicitlySkippedAndNeverUsesApplicantEmail() {
        approve(false, "station@example.test", false).block(TIMEOUT);
        assertThat(stored.getStationNotification().failure()).isEqualTo("POLICY_DISABLED");
        assertThat(stored.getStationNotification().state()).isEqualTo(State.SKIPPED);
        stored.setStationNotification(null);
        approve(true, "  ", false).block(TIMEOUT);
        assertThat(stored.getStationNotification().recipientEmail()).isNull();
        assertThat(stored.getStationNotification().failure()).isEqualTo("NO_STATION_EMAIL");
        assertThat(stored.getState()).isEqualTo(CardApplication.State.APPROVED);
        verifyNoInteractions(gateway, authors);
    }

    @Test
    void approvalAuditFailureKeepsIntentButReplayAndRestartNeverSendIt() {
        assertThatThrownBy(() -> approve(true, "station@example.test", true).block(TIMEOUT)).hasMessage("audit failed");
        assertThat(stored.getStationNotification().state()).isEqualTo(State.WAITING_BUSINESS);
        stored.setPendingAudit(null);
        newService().complete(attempt -> Mono.just(copy(stored))).block(TIMEOUT);
        assertThat(ApplicationReadModels.Detail.from(stored).stationNotification().state()).isEqualTo("NOT_STARTED");
        verifyNoInteractions(gateway, authors);
    }

    @Test
    void unavailableOwnerRecordsFailureBeforeAnySubscription() {
        when(authors.resolve("scope-a")).thenReturn(Mono.error(new IllegalStateException("private-owner-error")));
        approve(true, "station@example.test", false).block(TIMEOUT);
        assertFailure("NOTIFICATION_AUTHOR_UNAVAILABLE");
        verifyNoInteractions(gateway);
    }

    @Test
    void invalidConsoleBaseRecordsFailureWithoutSubscription() throws Exception {
        when(urls.getRaw()).thenReturn(URI.create("https://radio.example/?private=query").toURL());
        approve(true, "station@example.test", false).block(TIMEOUT);
        assertFailure("CONSOLE_LINK_UNAVAILABLE");
        verifyNoInteractions(gateway);
    }

    @Test
    void subscriptionFailureKeepsApprovalAndCannotReachEmitter() {
        when(gateway.subscribe(anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("private-email-error")));
        approve(true, "station@example.test", false).block(TIMEOUT);
        assertFailure("HALO_SUBSCRIPTION_FAILED");
        newService().complete(attempt -> Mono.just(copy(stored))).block(TIMEOUT);
        verify(gateway, times(1)).subscribe(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void submissionFailureIsVisibleWithoutRollingBackApprovalOrRetrying() {
        when(gateway.submit(any(), any())).thenReturn(Mono.error(new IllegalStateException("private-transport-error")));
        approve(true, "station@example.test", false).block(TIMEOUT);
        assertFailure("HALO_SUBMISSION_FAILED");
        newService().complete(attempt -> Mono.just(copy(stored))).block(TIMEOUT);
        verify(gateway, times(1)).subscribe(anyString(), anyString());
        verify(gateway, times(1)).submit(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"STARTED", "SUBMITTED_TO_HALO"})
    void unconfirmedWriteLeavesDurableUnknownAndNeverRetries(String failedState) {
        failWrite = candidate -> candidate.getStationNotification().state().name().equals(failedState);
        var approved = approve(true, "station@example.test", false).block(TIMEOUT);
        assertThat(approved.getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(stored.getStationNotification().state()).isEqualTo(
            failedState.equals("STARTED") ? State.WAITING_BUSINESS : State.STARTED);
        assertThat(ApplicationReadModels.Detail.from(stored).stationNotification().state())
            .isEqualTo(failedState.equals("STARTED") ? "NOT_STARTED" : "UNKNOWN");
        failWrite = ignored -> false;
        operations.indexesReady();
        newService().complete(attempt -> Mono.just(copy(stored))).block(TIMEOUT);
        assertThat(messages).hasSize(failedState.equals("STARTED") ? 0 : 1);
    }

    private Mono<CardApplication> approve(boolean enabled, String recipient, boolean failAudit) {
        return service.complete(attempt -> operations.run(() -> {
            var value = copy(stored);
            value.setState(CardApplication.State.PENDING);
            value.decide(new CardApplication.Decision(CardApplication.State.APPROVED, "system:qsl-applications", NOW, null));
            value.setPendingAudit(new AuditEvent("auto-event", NOW, "system:qsl-applications", "scope-a",
                "applications", "application-a", "AUTO_APPROVE", List.of()));
            service.plan(value, enabled, recipient, attempt);
            return operations.write(client.update(value)).flatMap(saved -> {
                if (failAudit) { return Mono.error(new IllegalStateException("audit failed")); }
                saved.setPendingAudit(null);
                return operations.write(client.update(saved));
            });
        }));
    }

    private void setKind(CardApplication.Kind kind) {
        stored.setSpec(new CardApplication.Spec("scope-a", kind, "BI1KBU/P", "JA1ABC/QRP", NOW,
            List.of(new CardApplication.Selection(null, null, null, "design", "卡款", "v1")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("private-recipient", null, "private-address", null, null, null), null, null),
            "applicant@example.test", "private-message", "private-digest"));
    }

    private void assertFailure(String code) {
        assertThat(stored.getState()).isEqualTo(CardApplication.State.APPROVED);
        assertThat(stored.getStationNotification().state()).isEqualTo(State.FAILED);
        assertThat(stored.getStationNotification().failure()).isEqualTo(code);
        assertThat(JSON.writeValueAsString(stored.getStationNotification())).doesNotContain("private-");
    }

    private ApplicationStationNotificationService newService() {
        return new ApplicationStationNotificationService(client, operations, maintenance, gateway, authors, urls,
            Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static CardApplication copy(CardApplication value) {
        return JSON.readValue(JSON.writeValueAsString(value), CardApplication.class);
    }
}
