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
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.ApplicationNotification.State;
import com.bi1kbu.qsl.application.ApplicationNotification.SubscriptionState;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.backup.QslMaintenance;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.ExternalUrlSupplier;
import run.halo.app.notification.UserIdentity;
import tools.jackson.databind.json.JsonMapper;

class ApplicationNotificationServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-11-11T06:07:08Z");
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationMailGateway gateway = mock(ApplicationMailGateway.class);
    private final ApplicationNotificationAuthor authors = mock(ApplicationNotificationAuthor.class);
    private final ExternalUrlSupplier urls = mock(ExternalUrlSupplier.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final com.bi1kbu.qsl.card.CardOperations cards = ApplicationTestSupport.cards(maintenance);
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, cards);
    private final List<ApplicationMailGateway.Notice> sent = new ArrayList<>();
    private final List<CardApplication> writes = new ArrayList<>();
    private ApplicationNotificationService service;
    private CardApplication stored;
    private Predicate<CardApplication> failWrite = ignored -> false;
    private int eventNumber;

    @BeforeEach
    void setup() throws Exception {
        operations.indexesReady();
        when(urls.getRaw()).thenReturn(URI.create("https://radio.example/halo/").toURL());
        service = newService();
        when(authors.resolve("scope-a")).thenReturn(Mono.just(UserIdentity.of("current-owner")));
        stored = new CardApplication();
        stored.setMetadata(RequestIdentity.metadata("application-a"));
        stored.getMetadata().setVersion(1L);
        stored.setProgressToken("private-progress-token");
        stored.setSpec(new CardApplication.Spec("scope-a", CardApplication.Kind.EYEBALL, "BI1KBU/P", "JA1ABC/QRP", NOW,
            List.of(new CardApplication.Selection(null, null, null, "design", "款名", "v1")),
            new CardApplication.Delivery(CardApplication.Route.DIRECT,
                new CardApplication.Contact("private-recipient", null, "private-address", "中国", "100000", "private-phone"), null, null),
            "fixed@example.test", "private-message", "private-digest"));
        when(client.fetch(eq(CardApplication.class), eq("application-a")))
            .thenAnswer(call -> Mono.fromSupplier(() -> copy(stored)));
        when(client.update(any(CardApplication.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            CardApplication candidate = call.getArgument(0);
            if (failWrite.test(candidate)) { throw new IllegalStateException("private-persistence-error"); }
            if (!candidate.getMetadata().getVersion().equals(stored.getMetadata().getVersion())) {
                throw new OptimisticLockingFailureException("stale version");
            }
            stored = copy(candidate);
            stored.getMetadata().setVersion(stored.getMetadata().getVersion() + 1);
            writes.add(copy(stored));
            return copy(stored);
        }));
        when(gateway.subscribeNewApplication(anyString(), anyString())).thenAnswer(call -> Mono.fromSupplier(() -> {
            assertThat(stored.getNotificationSubscription().state()).isEqualTo(SubscriptionState.STARTED);
            assertThat(last().state()).isEqualTo(State.STARTED);
            return new ApplicationMailGateway.SubscriptionIdentity("halo-subscription", "anonymousUser#fixed@example.test");
        }));
        when(gateway.submit(any(), any(UserIdentity.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            assertThat(last().state()).isEqualTo(State.STARTED);
            sent.add(call.getArgument(0));
            return ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO;
        }));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMIT", "APPROVE", "REJECT", "SOURCE_CHANGED", "REQUEST_CORRECTION", "CORRECTION_EXPIRED"})
    void applicationsWithoutPublicCredentialsDoNotPlanOrSubmitNotifications(String action) {
        stored.setProgressToken(null);

        service.complete(attempt -> operations.run(() -> prepare(action)
            .flatMap(value -> service.ready(value, null, attempt)))).block(TIMEOUT);

        assertThat(stored.getProgressToken()).isNull();
        assertThat(stored.getNotifications()).isEmpty();
        assertThat(stored.getNotificationSubscription()).isNull();
        assertThat(sent).isEmpty();
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
        verify(authors, never()).resolve(anyString());
    }

    @Test
    void existingWaitingNotificationsRemainUntouchedWithoutPublicCredentialsIncludingAfterRestart() {
        operations.run(() -> prepare("SUBMIT")).block(TIMEOUT);
        stored.setProgressToken(null);
        var original = copy(stored);
        for (int attemptNumber = 0; attemptNumber < 2; attemptNumber++) {
            service.complete(attempt -> operations.run(() ->
                service.ready(copy(stored), last().eventId(), attempt))).block(TIMEOUT);
            restart();
        }

        assertThat(stored.getNotifications()).isEqualTo(original.getNotifications());
        assertThat(stored.getNotificationSubscription()).isEqualTo(original.getNotificationSubscription());
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void aQueuedAttemptRechecksThatPublicCredentialsStillExistBeforeCallingHalo() {
        service.complete(attempt -> operations.run(() -> prepare("SUBMIT")
            .flatMap(value -> service.ready(value, value.getNotifications().getLast().eventId(), attempt)))
            .doOnNext(value -> stored.setProgressToken(null))).block(TIMEOUT);

        assertThat(last().state()).isEqualTo(State.NOT_STARTED);
        assertThat(stored.getNotificationSubscription().state()).isEqualTo(SubscriptionState.NOT_STARTED);
        assertThat(sent).isEmpty();
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void anonymousApplicationNotificationMeetsNativeReasonAuthorStorageSchema() {
        event("SUBMIT").block(TIMEOUT);
        var author = org.mockito.ArgumentCaptor.forClass(run.halo.app.notification.UserIdentity.class);
        verify(gateway).submit(any(), author.capture());
        ApplicationReasonSchemaAssertions.assertRequiredAuthor(author.getValue());
        assertThat(author.getValue()).isEqualTo(UserIdentity.of("current-owner"));
    }

    @Test
    void invalidOwnerRecordsFailureBeforeSubscriptionAndNeverReplaysIt() {
        when(authors.resolve("scope-a")).thenReturn(Mono.error(new ResponseStatusException(
            HttpStatus.SERVICE_UNAVAILABLE, "owner unavailable")));
        event("SUBMIT").block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.FAILED);
        assertThat(last().failure()).isEqualTo("NOTIFICATION_AUTHOR_UNAVAILABLE");
        assertThat(stored.getNotificationSubscription().state()).isEqualTo(SubscriptionState.NOT_STARTED);
        when(authors.resolve("scope-a")).thenReturn(Mono.just(UserIdentity.of("valid-again")));
        service.complete(attempt -> operations.run(() -> Mono.just(copy(stored)))).block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.FAILED);
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
    }

    @Test
    void automaticEventUsesTheCurrentOwnerAndOwnerLossDoesNotChangePreviousEvents() {
        event("SUBMIT").block(TIMEOUT);
        when(authors.resolve("scope-a")).thenReturn(Mono.just(UserIdentity.of("successor")));
        event("CORRECTION_EXPIRED").block(TIMEOUT);
        var author = org.mockito.ArgumentCaptor.forClass(UserIdentity.class);
        verify(gateway, times(2)).submit(any(), author.capture());
        assertThat(author.getAllValues()).containsExactly(UserIdentity.of("current-owner"), UserIdentity.of("successor"));
        when(authors.resolve("scope-a")).thenReturn(Mono.error(new IllegalStateException("role lookup failed")));
        event("APPROVE").block(TIMEOUT);
        assertThat(stored.getNotifications()).extracting(ApplicationNotification::state)
            .containsExactly(State.SUBMITTED_TO_HALO, State.SUBMITTED_TO_HALO, State.FAILED);
        assertThat(last().failure()).isEqualTo("NOTIFICATION_AUTHOR_UNAVAILABLE");
        verify(gateway, times(2)).submit(any(), any());
        verify(gateway, times(1)).subscribeNewApplication(anyString(), anyString());
    }

    @Test
    void subscribesOnlyOnceToFixedEmailAndEachNewEventIsSubmittedOnce() {
        var accepted = event("SUBMIT").block(TIMEOUT);
        event("APPROVE").block(TIMEOUT);
        event("REJECT").block(TIMEOUT);
        service.complete(attempt -> operations.run(() -> Mono.just(copy(stored)))).block(TIMEOUT);

        assertThat(accepted.getNotifications().getLast().state()).isEqualTo(State.SUBMITTED_TO_HALO);
        assertThat(stored.getNotifications()).extracting(ApplicationNotification::state)
            .containsExactly(State.SUBMITTED_TO_HALO, State.SUBMITTED_TO_HALO, State.SUBMITTED_TO_HALO);
        assertThat(sent).extracting(ApplicationMailGateway.Notice::status).containsExactly(
            ApplicationMailGateway.Status.ACCEPTED, ApplicationMailGateway.Status.APPROVED, ApplicationMailGateway.Status.REJECTED);
        verify(gateway, times(1)).subscribeNewApplication("application-a", "fixed@example.test");
        assertThat(sent.getFirst().progressUrl().toString()).isEqualTo(
            "https://radio.example/halo/apis/api.qsl.halo.run/v1alpha1/application-progress#application-a/private-progress-token");
        assertThat(sent.getFirst().stationCallsign()).isEqualTo("BI1KBU/P");
        assertThat(sent.getFirst().recipientCallsign()).isEqualTo("JA1ABC/QRP");
    }

    @Test
    void waitsForBureauPreparationBeforeInitialSubscriptionAndSend() {
        var attempt = new ApplicationNotificationService.Attempt();
        operations.run(() -> prepare("SUBMIT").flatMap(value -> {
            value.setPreparationPending(true);
            return operations.write(client.update(value)).flatMap(saved -> service.ready(saved, "event-1", attempt));
        })).block(TIMEOUT);
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        assertThat(last().state()).isEqualTo(State.WAITING_BUSINESS);

        service.complete(next -> operations.run(() -> {
            var value = copy(stored);
            String event = service.waitingEvent(value);
            value.setPreparationPending(false);
            return operations.write(client.update(value)).flatMap(saved -> service.ready(saved, event, next));
        })).block(TIMEOUT);

        assertThat(last().state()).isEqualTo(State.SUBMITTED_TO_HALO);
        assertThat(sent).hasSize(1);
    }

    @Test
    void auditFailureRetainsWaitingIntentAndNeverCallsHalo() {
        assertThatThrownBy(() -> service.complete(attempt -> operations.run(() -> prepare("SUBMIT")
            .then(Mono.error(new IllegalStateException("audit failed"))))).block(TIMEOUT))
            .hasMessage("audit failed");
        assertThat(last().state()).isEqualTo(State.WAITING_BUSINESS);
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
    }

    @Test
    void successfulAutoRejectionStillNotifiesBeforeReturningOriginalBusinessConflict() {
        event("SUBMIT").block(TIMEOUT);
        var conflict = new ResponseStatusException(HttpStatus.CONFLICT, "source changed");
        assertThatThrownBy(() -> service.complete(attempt -> operations.run(() -> prepare("SOURCE_CHANGED")
            .flatMap(saved -> service.ready(saved, "event-2", attempt)).then(Mono.error(conflict))))
            .block(TIMEOUT)).isSameAs(conflict);
        assertThat(sent).extracting(ApplicationMailGateway.Notice::status)
            .containsExactly(ApplicationMailGateway.Status.ACCEPTED, ApplicationMailGateway.Status.REJECTED);
    }

    @Test
    void failedInitialSubscriptionStopsThisAndAllLaterEventsWithoutRollingBackBusiness() {
        when(gateway.subscribeNewApplication(anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("private email failure")));
        assertThat(event("SUBMIT").block(TIMEOUT)).isNotNull();
        event("APPROVE").block(TIMEOUT);
        assertThat(stored.getNotificationSubscription().state()).isEqualTo(SubscriptionState.FAILED);
        assertThat(stored.getNotifications()).extracting(ApplicationNotification::state).containsOnly(State.SKIPPED);
        assertThat(sent).isEmpty();
        verify(gateway, times(1)).subscribeNewApplication(anyString(), anyString());
        assertThat(JSON.writeValueAsString(stored.getNotificationSubscription())).doesNotContain("private email failure");
    }

    @Test
    void emitFailureDoesNotRecreateSuccessfulSubscriptionOrBlockTheNextDistinctEvent() {
        event("SUBMIT").block(TIMEOUT);
        when(gateway.submit(any(), any(UserIdentity.class))).thenReturn(Mono.error(new IllegalStateException("private transport failure")));
        event("APPROVE").block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.FAILED);
        assertThat(last().failure()).isEqualTo("HALO_SUBMISSION_FAILED");
        when(gateway.submit(any(), any(UserIdentity.class))).thenReturn(Mono.just(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO));
        event("REJECT").block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.SUBMITTED_TO_HALO);
        verify(gateway, times(1)).subscribeNewApplication(anyString(), anyString());
        verify(gateway, times(3)).submit(any(), any(UserIdentity.class));
    }

    @Test
    void lostSubmitResultLeavesUnknownAndRestartDoesNotResend() {
        failWrite = value -> value.getNotifications().getLast().state() == State.SUBMITTED_TO_HALO;
        assertThat(event("SUBMIT").block(TIMEOUT)).isNotNull();
        assertThat(last().state()).isEqualTo(State.STARTED);
        assertThat(last().finishedAt()).isNull();
        assertThat(sent).hasSize(1);
        restart();
        service.complete(attempt -> operations.run(() -> service.ready(copy(stored), "event-1", attempt))).block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.STARTED);
        assertThat(sent).hasSize(1);
    }

    @Test
    void lostSubscriptionResultLeavesUnknownAndPreventsFutureSubscribingOrEmission() {
        failWrite = value -> value.getNotificationSubscription() != null
            && value.getNotificationSubscription().state() == SubscriptionState.SUBSCRIBED;
        event("SUBMIT").block(TIMEOUT);
        assertThat(stored.getNotificationSubscription().state()).isEqualTo(SubscriptionState.STARTED);
        assertThat(sent).isEmpty();
        restart();
        event("APPROVE").block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.SKIPPED);
        verify(gateway, times(1)).subscribeNewApplication(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"WAITING_BUSINESS", "NOT_STARTED", "STARTED"})
    void restartedOrRestoredApplicationNeverCreatesTicketForHistoricalIntent(String state) {
        operations.run(() -> prepare("SUBMIT")).block(TIMEOUT);
        var previous = last();
        stored.setNotifications(List.of(new ApplicationNotification(previous.eventId(), previous.originSession(),
            previous.status(), previous.occurredAt(), null, State.valueOf(state), null, null, null)));
        restart();
        service.complete(attempt -> operations.run(() -> service.ready(copy(stored), "event-1", attempt))).block(TIMEOUT);
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        verify(gateway, never()).submit(any(), any());
        assertThat(last().state()).isEqualTo(state.equals("WAITING_BUSINESS") ? State.SKIPPED : State.valueOf(state));
    }

    @Test
    void sameProcessRestoreInvalidatesHistoricalWaitingIntentButNewBusinessCanStillNotify() {
        operations.run(() -> prepare("SUBMIT")).block(TIMEOUT);
        maintenance.begin("restore").block(TIMEOUT);
        service.resetSession();
        maintenance.finish("restore");
        service.complete(attempt -> operations.run(() -> service.ready(copy(stored), "event-1", attempt))).block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.SKIPPED);
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        // A different, newly accepted application may subscribe after maintenance.
        stored.setNotifications(List.of());
        stored.setNotificationSubscription(null);
        event("SUBMIT").block(TIMEOUT);
        assertThat(last().state()).isEqualTo(State.SUBMITTED_TO_HALO);
    }

    @Test
    void configuredPublicUrlIsRequiredAndFailureNeverSubscribes() {
        when(urls.getRaw()).thenReturn(null);
        assertThat(event("SUBMIT").block(TIMEOUT)).isNotNull();
        assertThat(last().state()).isEqualTo(State.FAILED);
        assertThat(last().failure()).isEqualTo("PUBLIC_LINK_UNAVAILABLE");
        verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
    }

    @Test
    void correctionNoticeUsesSavedRoundDeadlineAndTokenButNoContactData() {
        event("SUBMIT").block(TIMEOUT);
        stored.setCorrections(List.of(new ApplicationCorrection("round-1", "private-digest", "private-correction-token", "private-actor",
            NOW, NOW.plusSeconds(604800), "请补齐邮编", null)));
        event("REQUEST_CORRECTION").block(TIMEOUT);
        var notice = sent.getLast();
        assertThat(notice.correction().deadline()).isEqualTo(NOW.plusSeconds(604800));
        assertThat(notice.correction().instructions()).isEqualTo("请补齐邮编");
        assertThat(notice.correction().url().toString()).endsWith("application-correction#application-a/round-1/private-correction-token");
        assertThat(JSON.writeValueAsString(notice)).doesNotContain("private-address", "private-phone", "private-actor", "private-message", "private-digest");
        event("CORRECTION_EXPIRED").block(TIMEOUT);
        assertThat(sent.getLast().status()).isEqualTo(ApplicationMailGateway.Status.CORRECTION_EXPIRED);
        assertThat(sent.getLast().correction()).isNull();
    }

    @Test
    void gatesAreFreeDuringHaloIoButMaintenanceWaitsUntilResultIsPersisted() throws Exception {
        var emitted = Sinks.<ApplicationMailGateway.SubmissionResult>one();
        when(gateway.submit(any(), any(UserIdentity.class))).thenReturn(emitted.asMono());
        var request = event("SUBMIT").toFuture();
        assertThat(last().state()).isEqualTo(State.STARTED);
        assertThat(operations.run(() -> Mono.just("available")).block(TIMEOUT)).isEqualTo("available");
        var drained = maintenance.begin("backup").toFuture();
        try {
            assertThat(drained.isDone()).isFalse();
            emitted.tryEmitValue(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);
            assertThat(request.get(3, TimeUnit.SECONDS).getNotifications().getLast().state()).isEqualTo(State.SUBMITTED_TO_HALO);
            drained.get(3, TimeUnit.SECONDS);
            assertThat(last().state()).isEqualTo(State.SUBMITTED_TO_HALO);
        } finally { maintenance.finish("backup"); }
    }

    @Test
    void maintenancePreventsStartingBusinessOrNotifications() {
        maintenance.begin("backup").block(TIMEOUT);
        try {
            assertThatThrownBy(() -> event("SUBMIT").block(TIMEOUT)).isInstanceOf(ResponseStatusException.class);
            assertThat(writes).isEmpty();
            verify(gateway, never()).subscribeNewApplication(anyString(), anyString());
        } finally { maintenance.finish("backup"); }
    }

    @Test
    void privateReadProjectionExposesOnlySafeNotificationStatusFields() {
        event("SUBMIT").block(TIMEOUT);
        var detail = ApplicationReadModels.Detail.from(stored);
        var tree = JSON.valueToTree(detail);
        assertThat(tree.get("notificationSubscription").propertyNames()).containsExactlyInAnyOrder("state", "startedAt", "finishedAt", "failure");
        assertThat(tree.get("notifications").get(0).propertyNames()).containsExactlyInAnyOrder("status", "occurredAt", "state", "startedAt", "finishedAt", "failure");
        assertThat(JSON.writeValueAsString(detail)).doesNotContain("originSession", "eventId", "progressUrl", "private-progress-token", "private-digest");
    }

    private Mono<CardApplication> event(String action) {
        return service.complete(attempt -> operations.run(() -> prepare(action)
            .flatMap(value -> service.ready(value, value.getNotifications().getLast().eventId(), attempt))));
    }

    private Mono<CardApplication> prepare(String action) {
        var value = copy(stored);
        value.setPendingAudit(new AuditEvent("event-" + (++eventNumber), NOW, "anonymous", "scope-a", "CardApplication", "application-a", action, List.of()));
        service.plan(value);
        // The caller's business audit is complete before ready can mint a one-invocation ticket.
        value.setPendingAudit(null);
        return operations.write(client.update(value));
    }

    private ApplicationNotificationService newService() {
        return new ApplicationNotificationService(client, operations, maintenance, gateway, urls, authors, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void restart() {
        failWrite = ignored -> false;
        cards.indexesReady();
        operations.indexesReady();
        service = newService();
    }

    private ApplicationNotification last() { return stored.getNotifications().getLast(); }
    private static CardApplication copy(CardApplication value) { return JSON.readValue(JSON.writeValueAsString(value), CardApplication.class); }
}
