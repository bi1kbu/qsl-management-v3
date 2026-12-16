package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.notification.Subscription;
import run.halo.app.extension.Metadata;
import run.halo.app.notification.NotificationCenter;
import run.halo.app.notification.NotificationReasonEmitter;
import run.halo.app.notification.ReasonPayload;
import run.halo.app.notification.UserIdentity;

class ApplicationMailGatewayTest {
    private final NotificationCenter center = mock(NotificationCenter.class);
    private final NotificationReasonEmitter emitter = mock(NotificationReasonEmitter.class);
    private final ApplicationMailGateway gateway = new ApplicationMailGateway(center, emitter);
    private static final Instant OCCURRED_AT = Instant.parse("2026-11-11T02:03:04Z");
    private static final URI PROGRESS_URL = URI.create("https://example.test/application#private-token");

    @Test
    void subscribesAnonymousEmailToOnlyTheNewApplicationAndReturnsTheHostIdentity() {
        allowSubscription();

        var result = gateway.subscribeNewApplication(" application-a ", " applicant@example.test ").block();

        assertThat(result).isEqualTo(new ApplicationMailGateway.SubscriptionIdentity(
            "subscription-generated-by-halo", "anonymousUser#applicant@example.test"));
        var subscriber = ArgumentCaptor.forClass(Subscription.Subscriber.class);
        var interest = ArgumentCaptor.forClass(Subscription.InterestReason.class);
        verify(center).subscribe(subscriber.capture(), interest.capture());
        assertThat(subscriber.getValue().getName()).isEqualTo("anonymousUser#applicant@example.test");
        assertThat(interest.getValue().getReasonType()).isEqualTo(ApplicationMailGateway.REASON_TYPE);
        assertThat(interest.getValue().getSubject().getApiVersion()).isEqualTo("qsl-management-v3.bi1kbu.com/v1alpha1");
        assertThat(interest.getValue().getSubject().getKind()).isEqualTo("CardApplication");
        assertThat(interest.getValue().getSubject().getName()).isEqualTo("application-a");
        assertThat(interest.getValue().getExpression()).isNull();
        verifyNoInteractions(emitter);
    }

    @ParameterizedTest
    @MethodSource("invalidApplicationIds")
    void rejectsMissingOrOversizedApplicationIdentityBeforeAnyHostCall(String applicationId) {
        assertThatThrownBy(() -> gateway.subscribeNewApplication(
            applicationId, "applicant@example.test").block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> gateway.submit(new ApplicationMailGateway.Notice(
            applicationId, "BI1KBU", "JA1ABC", ApplicationMailGateway.ApplicationType.PHYSICAL_QSL,
            ApplicationMailGateway.Status.ACCEPTED, OCCURRED_AT, PROGRESS_URL, null),
            UserIdentity.of("reviewer")).block()).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @ParameterizedTest
    @MethodSource("invalidEmails")
    void rejectsMissingInvalidOrOversizedEmailBeforeCreatingASubscription(String email) {
        assertThatThrownBy(() -> gateway.subscribeNewApplication("application-a", email).block())
            .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @ParameterizedTest
    @MethodSource("invalidProgressUrls")
    void rejectsNonHttpOrNonAbsoluteProgressLinksBeforeSubmittingAnEvent(URI progressUrl) {
        assertThatThrownBy(() -> gateway.submit(new ApplicationMailGateway.Notice(
            "application-a", "BI1KBU", "JA1ABC", ApplicationMailGateway.ApplicationType.PHYSICAL_QSL,
            ApplicationMailGateway.Status.ACCEPTED, OCCURRED_AT, progressUrl, null),
            UserIdentity.of("reviewer")).block()).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @Test
    void keepsTheExactSubjectAndEmailAtTheirAcceptedLengthBoundaries() {
        allowSubscription();
        var captured = capturePayload();
        String applicationId = "a".repeat(253);
        String email = "a".repeat(307) + "@example.test";
        var link = URI.create("http://localhost:8095/application?view=progress#private-token");

        var subscription = gateway.subscribeNewApplication(applicationId, email).block();
        gateway.submit(new ApplicationMailGateway.Notice(" " + applicationId + " ", "BI1KBU", "JA1ABC",
            ApplicationMailGateway.ApplicationType.PHYSICAL_QSL, ApplicationMailGateway.Status.ACCEPTED,
            OCCURRED_AT, link, null), UserIdentity.of("reviewer")).block();

        var interest = ArgumentCaptor.forClass(Subscription.InterestReason.class);
        verify(center).subscribe(any(), interest.capture());
        assertThat(interest.getValue().getSubject().getName()).isEqualTo(applicationId);
        assertThat(subscription.subscriberName()).isEqualTo("anonymousUser#" + email);
        assertThat(captured.get().getSubject().getName()).isEqualTo(applicationId);
        assertThat(captured.get().getSubject().getUrl()).isEqualTo(link.toString());
    }

    @ParameterizedTest
    @CsvSource({"ACCEPTED, 已受理", "APPROVED, 审核通过", "REJECTED, 审核拒绝", "CORRECTION_EXPIRED, 补正超期拒绝"})
    void submitsOnlyAllowedNoticeFieldsWithoutRecreatingTheSubscription(
        ApplicationMailGateway.Status status, String expectedStatus) {
        var captured = capturePayload();
        var notice = notice(ApplicationMailGateway.ApplicationType.ONLINE_EYEBALL, status);
        var author = UserIdentity.of("reviewer");

        var result = gateway.submit(notice, author).block();

        assertThat(result).isEqualTo(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);
        var payload = captured.get();
        assertThat(payload.getAuthor()).isEqualTo(author);
        assertThat(payload.getSubject().getApiVersion()).isEqualTo("qsl-management-v3.bi1kbu.com/v1alpha1");
        assertThat(payload.getSubject().getKind()).isEqualTo("CardApplication");
        assertThat(payload.getSubject().getName()).isEqualTo("application-a");
        assertThat(payload.getSubject().getTitle()).isEqualTo("线上眼球换卡：" + expectedStatus);
        assertThat(payload.getSubject().getUrl()).isEqualTo(PROGRESS_URL.toString());
        assertThat(payload.getAttributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
            "stationCallsign", "BI1KBU/P",
            "recipientCallsign", "JA1ABC/QRP",
            "applicationType", "线上眼球换卡",
            "status", expectedStatus,
            "occurredAt", "2026-11-11T02:03:04Z",
            "progressUrl", PROGRESS_URL.toString()));
        verifyNoInteractions(center);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.test/correction#round-token", "http://localhost:8095/correction#round-token"})
    void correctionRequiredIncludesOnlyItsLinkUtcDeadlineAndInstructionsWithoutResubscribing(String url) {
        var captured = capturePayload();
        var correction = new ApplicationMailGateway.Correction(URI.create(url), OCCURRED_AT.plusSeconds(604800),
            "  补齐邮编\n核对收件人  ");
        var notice = new ApplicationMailGateway.Notice("application-a", "BI1KBU/P", "JA1ABC/QRP",
            ApplicationMailGateway.ApplicationType.PHYSICAL_QSL, ApplicationMailGateway.Status.CORRECTION_REQUIRED,
            OCCURRED_AT, PROGRESS_URL, correction);

        var result = gateway.submit(notice, UserIdentity.of("reviewer")).block();

        assertThat(result).isEqualTo(ApplicationMailGateway.SubmissionResult.SUBMITTED_TO_HALO);
        assertThat(captured.get().getSubject().getName()).isEqualTo("application-a");
        assertThat(captured.get().getSubject().getTitle()).isEqualTo("实体QSL卡申请：需要补正");
        assertThat(captured.get().getAttributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
            "stationCallsign", "BI1KBU/P", "recipientCallsign", "JA1ABC/QRP", "applicationType", "实体QSL卡申请",
            "status", "需要补正", "occurredAt", OCCURRED_AT.toString(), "progressUrl", PROGRESS_URL.toString(),
            "correctionUrl", url, "deadline", "2026-11-18T02:03:04Z", "instructions", "补齐邮编\n核对收件人"));
        verifyNoInteractions(center);
    }

    @Test
    void missingAuthorCannotReachHaloWithAnInvalidReason() {
        assertThatThrownBy(() -> gateway.submit(notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL,
            ApplicationMailGateway.Status.REJECTED), null).block()).isInstanceOf(NullPointerException.class)
            .hasMessage("Notification author is required");
        verifyNoInteractions(center, emitter);
    }

    @Test
    void correctionRequiredCannotOmitItsCorrection() {
        assertThatThrownBy(() -> notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL,
            ApplicationMailGateway.Status.CORRECTION_REQUIRED)).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @ParameterizedTest
    @EnumSource(value = ApplicationMailGateway.Status.class, names = "CORRECTION_REQUIRED", mode = EnumSource.Mode.EXCLUDE)
    void otherStatusesCannotCarryAWorkingCorrectionLink(ApplicationMailGateway.Status status) {
        var correction = new ApplicationMailGateway.Correction(URI.create("https://example.test/correction#token"),
            OCCURRED_AT.plusSeconds(604800), "补齐邮编");
        assertThatThrownBy(() -> new ApplicationMailGateway.Notice("application-a", "BI1KBU", "JA1ABC",
            ApplicationMailGateway.ApplicationType.PHYSICAL_QSL, status, OCCURRED_AT, PROGRESS_URL, correction))
            .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @ParameterizedTest
    @MethodSource("invalidProgressUrls")
    void rejectsNonHttpOrNonAbsoluteCorrectionLinks(URI url) {
        assertThatThrownBy(() -> new ApplicationMailGateway.Correction(url, OCCURRED_AT, "补齐邮编"))
            .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @Test
    void rejectsMissingCorrectionDeadlineAndMissingNoticeStatus() {
        assertThatThrownBy(() -> new ApplicationMailGateway.Correction(PROGRESS_URL, null, "补齐邮编"))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL, null))
            .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @ParameterizedTest
    @MethodSource("invalidInstructions")
    void rejectsMissingOrOversizedCorrectionInstructions(String instructions) {
        assertThatThrownBy(() -> new ApplicationMailGateway.Correction(PROGRESS_URL, OCCURRED_AT, instructions))
            .isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(center, emitter);
    }

    @Test
    void acceptsTheExistingCorrectionInstructionLengthLimitWithoutTruncation() {
        String instructions = "核".repeat(2000);
        assertThat(new ApplicationMailGateway.Correction(PROGRESS_URL, OCCURRED_AT, instructions).instructions())
            .isEqualTo(instructions);
    }

    @Test
    void mapsPhysicalQslToItsFixedApplicationTypeText() {
        var captured = capturePayload();

        gateway.submit(notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL,
            ApplicationMailGateway.Status.ACCEPTED), UserIdentity.of("reviewer")).block();

        assertThat(captured.get().getAttributes()).containsEntry("applicationType", "实体QSL卡申请");
        verifyNoInteractions(center);
    }

    @Test
    void propagatesSubscriptionFailureWithoutSubmittingAnEvent() {
        var failure = new IllegalStateException("Halo subscription write failed");
        when(center.subscribe(any(), any())).thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> gateway.subscribeNewApplication(
            "application-a", "applicant@example.test").block()).isSameAs(failure);

        verify(center).subscribe(any(), any());
        verifyNoInteractions(emitter);
    }

    @Test
    void propagatesEventSubmissionFailureWithoutRetryOrSubscriptionChange() {
        var failure = new IllegalStateException("Halo Reason write failed");
        when(emitter.emit(eq(ApplicationMailGateway.REASON_TYPE), any())).thenReturn(Mono.error(failure));

        assertThatThrownBy(() -> gateway.submit(notice(ApplicationMailGateway.ApplicationType.PHYSICAL_QSL,
            ApplicationMailGateway.Status.APPROVED), UserIdentity.of("reviewer")).block()).isSameAs(failure);

        verify(emitter).emit(eq(ApplicationMailGateway.REASON_TYPE), any());
        verifyNoInteractions(center);
    }

    private AtomicReference<ReasonPayload> capturePayload() {
        var captured = new AtomicReference<ReasonPayload>();
        when(emitter.emit(eq(ApplicationMailGateway.REASON_TYPE), any())).thenAnswer(call -> {
            Consumer<ReasonPayload.ReasonPayloadBuilder> callback = call.getArgument(1);
            var builder = ReasonPayload.builder();
            callback.accept(builder);
            captured.set(builder.build());
            return Mono.empty();
        });
        return captured;
    }

    private void allowSubscription() {
        when(center.subscribe(any(), any())).thenAnswer(call -> {
            var subscription = new Subscription();
            var metadata = new Metadata();
            metadata.setName("subscription-generated-by-halo");
            subscription.setMetadata(metadata);
            var spec = new Subscription.Spec();
            spec.setSubscriber(call.getArgument(0));
            spec.setReason(call.getArgument(1));
            subscription.setSpec(spec);
            return Mono.just(subscription);
        });
    }

    private static Stream<String> invalidApplicationIds() {
        return Stream.of(null, "", " \t\n ", "a".repeat(254));
    }

    private static Stream<String> invalidEmails() {
        return Stream.of(null, "", " \t ", "missing-at", "has space@example.test",
            "a".repeat(308) + "@example.test");
    }

    private static Stream<URI> invalidProgressUrls() {
        return Stream.of(null, URI.create("/application#token"), URI.create("//example.test/application"),
            URI.create("javascript:alert(1)"), URI.create("https:///application"));
    }

    private static Stream<String> invalidInstructions() {
        return Stream.of(null, "", " \t\n ", "核".repeat(2001));
    }

    private static ApplicationMailGateway.Notice notice(ApplicationMailGateway.ApplicationType type,
                                                        ApplicationMailGateway.Status status) {
        return new ApplicationMailGateway.Notice("application-a", "BI1KBU/P", "JA1ABC/QRP",
            type, status, OCCURRED_AT, PROGRESS_URL, null);
    }
}
