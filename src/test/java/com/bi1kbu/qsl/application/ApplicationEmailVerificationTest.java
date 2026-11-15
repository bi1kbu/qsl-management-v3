package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class ApplicationEmailVerificationTest {
    private static final String REQUEST = "11111111-1111-4111-8111-111111111111";
    private static final String SECOND_REQUEST = "22222222-2222-4222-8222-222222222222";
    private static final String TOKEN = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final String OTHER_TOKEN = Base64.getUrlEncoder().withoutPadding()
        .encodeToString("01234567890123456789012345678901".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    private static final String EMAIL = "Visitor@example.invalid";
    private static final Instant START = Instant.parse("2026-11-11T00:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(START);
    private final SecureRandom random = mock(SecureRandom.class);
    private final QslMaintenance maintenance = new QslMaintenance();
    private final ApplicationOperations operations = new ApplicationOperations(maintenance, ApplicationTestSupport.cards(maintenance));
    private final ApplicationSettingsService settings = mock(ApplicationSettingsService.class);
    private final ApplicationEmailConfiguration configuration = mock(ApplicationEmailConfiguration.class);
    private final ApplicationVerificationMailGateway mail = mock(ApplicationVerificationMailGateway.class);
    private final ApplicationNotificationAuthor authors = mock(ApplicationNotificationAuthor.class);
    private final ApplicationPublicRateLimits limits = new ApplicationPublicRateLimits(RateLimiterRegistry.ofDefaults(), clock, 100);
    private final AtomicReference<String> sentCode = new AtomicReference<>();
    private final ApplicationEmailVerification service = service(100);
    private final CallsignInstance instance = new CallsignInstance();

    @BeforeEach
    void setup() {
        operations.indexesReady();
        when(clock.instant()).thenAnswer(call -> now.get());
        when(random.nextInt(anyInt())).thenReturn(12345, 234567, 345678);
        var count = new AtomicInteger();
        doAnswer(call -> { Arrays.fill(call.getArgument(0, byte[].class), (byte) count.incrementAndGet()); return null; })
            .when(random).nextBytes(any(byte[].class));
        instance.setMetadata(RequestIdentity.metadata("a"));
        instance.setSpec(new CallsignInstance.Spec("BI1AAA", "owner", "activity", true, false,
            "owner", START, "owner", START, START, 0));
        when(settings.openWithinOperation(anyString(), any())).thenReturn(Mono.just(
            new ApplicationSettingsService.OpenInstance(instance, 2, true)));
        when(configuration.requireReady()).thenReturn(Mono.empty());
        when(authors.resolve(anyString())).thenReturn(Mono.just(run.halo.app.notification.UserIdentity.of("owner")));
        when(mail.submit(anyString(), anyString(), anyString(), anyString(), any())).thenAnswer(call -> {
            sentCode.set(call.getArgument(3));
            return Mono.empty();
        });
    }

    @Test
    void ownerLossAfterCodeIssuePreventsVerificationAndUseOfAnAlreadyVerifiedProof() {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        var verified = verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get());
        when(authors.resolve("a")).thenReturn(Mono.error(new ResponseStatusException(
            HttpStatus.SERVICE_UNAVAILABLE, "owner unavailable")));
        status(503, () -> verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()));
        status(503, () -> service.assertVerifiedWithinOperation("a", REQUEST, EMAIL, TOKEN, verified.proof()).block());
        verify(mail, times(1)).submit(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void sixDigitCodeExpiresInTenMinutesAndSuccessfulVerificationReturnsAStableBoundProof() {
        var challenge = send(service, REQUEST, EMAIL, "192.0.2.1");
        assertThat(sentCode.get()).isEqualTo("012345");
        assertThat(challenge.expiresAt()).isEqualTo(START.plusSeconds(600));
        var verified = verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get());
        assertThat(verified.proof()).matches("[A-Za-z0-9_-]{43}");
        assertThat(Base64.getUrlDecoder().decode(verified.proof())).hasSize(32);
        assertThat(verified.expiresAt()).isEqualTo(challenge.expiresAt());
        assertThat(verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get())).isEqualTo(verified);
        service.assertVerifiedWithinOperation(" a ", REQUEST, " " + EMAIL + " ", TOKEN, verified.proof()).block();
        verify(mail).submit("a", "BI1AAA", EMAIL, "012345", challenge.expiresAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "request", "email", "token", "proof"})
    void aVerifiedProofCannotBeReusedWithAnotherIdentity(String changed) {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        var verified = verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get());
        status(400, () -> service.assertVerifiedWithinOperation(changed.equals("scope") ? "b" : "a",
            changed.equals("request") ? SECOND_REQUEST : REQUEST,
            changed.equals("email") ? "visitor@example.invalid" : EMAIL,
            changed.equals("token") ? OTHER_TOKEN : TOKEN,
            changed.equals("proof") ? TOKEN : verified.proof()).block());
    }

    @Test
    void wrongRequestIdentityCannotUseTheCodeOrExhaustTheOriginalRequestsAttempts() {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        for (int i = 0; i < 6; i++) {
            status(400, () -> verifyCode(service, SECOND_REQUEST, EMAIL, TOKEN, sentCode.get()));
        }
        assertThat(verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()).proof()).isNotBlank();
    }

    @Test
    void fiveWrongAttemptsExhaustTheCodeButFourWrongAttemptsStillAllowTheCorrectCode() {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        for (int i = 0; i < 5; i++) { status(400, () -> verifyCode(service, REQUEST, EMAIL, TOKEN, "wrong")); }
        status(400, () -> verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()));
        now.set(START.plusSeconds(60));
        send(service, REQUEST, EMAIL, "192.0.2.1");
        for (int i = 0; i < 4; i++) { status(400, () -> verifyCode(service, REQUEST, EMAIL, TOKEN, "wrong")); }
        assertThat(verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()).proof()).isNotBlank();
    }

    @Test
    void codeAndProofAreInvalidAtTheExactDeadlineAndVerificationDoesNotExtendIt() {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        now.set(START.plusSeconds(600).minusNanos(1));
        var verified = verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get());
        now.set(START.plusSeconds(600));
        status(400, () -> service.assertVerifiedWithinOperation("a", REQUEST, EMAIL, TOKEN, verified.proof()).block());
        status(400, () -> verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()));
    }

    @Test
    void requestingANewCodeReplacesThePreviousRoundWithoutResendingItAutomatically() {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        String previous = sentCode.get();
        now.set(START.plusSeconds(60));
        send(service, REQUEST, EMAIL, "192.0.2.1");
        status(400, () -> verifyCode(service, REQUEST, EMAIL, TOKEN, previous));
        assertThat(verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()).proof()).isNotBlank();
        verify(mail, times(2)).submit(anyString(), anyString(), anyString(), anyString(), any());
    }

    @ParameterizedTest
    @EnumSource(CardApplication.Kind.class)
    void sendingAndVerifyingCheckTheCorrespondingKindAndCurrentSwitch(CardApplication.Kind kind) {
        var settingKind = kind == CardApplication.Kind.QSL ? ApplicationSettingsService.Kind.QSL
            : ApplicationSettingsService.Kind.EYEBALL;
        when(settings.openWithinOperation("a", settingKind))
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND)));
        status(404, () -> service.send("a", kind, REQUEST, EMAIL, TOKEN, "192.0.2.1").block());
        status(404, () -> service.verify("a", kind, REQUEST, EMAIL, TOKEN, "012345").block());
        when(settings.openWithinOperation("a", settingKind))
            .thenReturn(Mono.just(new ApplicationSettingsService.OpenInstance(instance, 2, false)));
        status(404, () -> service.send("a", kind, REQUEST, EMAIL, TOKEN, "192.0.2.1").block());
        verifyNoInteractions(mail, configuration);
    }

    @Test
    void badMailConfigurationRejectsSendingWithoutClaimingSuccessOrConsumingTheSendInterval() {
        when(configuration.requireReady()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)));
        status(503, () -> send(service, REQUEST, EMAIL, "192.0.2.1"));
        verifyNoInteractions(mail);
        when(configuration.requireReady()).thenReturn(Mono.empty());
        send(service, REQUEST, EMAIL, "192.0.2.1");
    }

    @Test
    void mailSubmissionFailureRemainsFailureAndDoesNotAutomaticallyEmitAgain() {
        when(mail.submit(anyString(), anyString(), anyString(), anyString(), any()))
            .thenReturn(Mono.error(new IllegalStateException("PRIVATE_MAIL_FAILURE")));
        assertThatThrownBy(() -> send(service, REQUEST, EMAIL, "192.0.2.1"))
            .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(503);
                assertThat(error.getMessage()).doesNotContain("PRIVATE_MAIL_FAILURE");
                assertThat(error.getCause()).isNull();
            });
        verify(mail).submit(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void capacityRejectsNewRequestsWithoutEvictingAValidProofAndExpiredEntriesAreReclaimed() {
        var bounded = service(1);
        send(bounded, REQUEST, EMAIL, "192.0.2.1");
        var proof = verifyCode(bounded, REQUEST, EMAIL, TOKEN, sentCode.get()).proof();
        status(503, () -> send(bounded, SECOND_REQUEST, "other@example.invalid", "192.0.2.2"));
        bounded.assertVerifiedWithinOperation("a", REQUEST, EMAIL, TOKEN, proof).block();
        now.set(START.plusSeconds(600));
        send(bounded, SECOND_REQUEST, "other@example.invalid", "192.0.2.2");
        assertThat(verifyCode(bounded, SECOND_REQUEST, "other@example.invalid", TOKEN, sentCode.get()).proof()).isNotBlank();
    }

    @Test
    void restartOrPluginStopLosesUnfinishedVerificationInsteadOfInventingAProof() {
        send(service, REQUEST, EMAIL, "192.0.2.1");
        String proof = verifyCode(service, REQUEST, EMAIL, TOKEN, sentCode.get()).proof();
        status(400, () -> service(100).assertVerifiedWithinOperation("a", REQUEST, EMAIL, TOKEN, proof).block());
        service.close();
        status(400, () -> service.assertVerifiedWithinOperation("a", REQUEST, EMAIL, TOKEN, proof).block());
    }

    @Test
    void invalidRequestIdentityOrMaintenanceCannotReachMail() {
        status(400, () -> service.send("a", CardApplication.Kind.QSL, "bad-id", EMAIL, TOKEN, "192.0.2.1").block());
        status(400, () -> service.send("a", CardApplication.Kind.QSL, REQUEST, " ", TOKEN, "192.0.2.1").block());
        status(400, () -> service.send("a", CardApplication.Kind.QSL, REQUEST, EMAIL, "bad-token", "192.0.2.1").block());
        maintenance.begin("backup").block();
        try { status(503, () -> send(service, REQUEST, EMAIL, "192.0.2.1")); }
        finally { maintenance.finish("backup"); }
        verifyNoInteractions(mail, settings, configuration);
    }

    private ApplicationEmailVerification service(int capacity) {
        return new ApplicationEmailVerification(operations, settings, configuration, mail, limits, authors, clock, random, capacity);
    }

    private static ApplicationEmailVerification.ChallengeReceipt send(ApplicationEmailVerification target,
        String requestId, String email, String sourceIp) {
        return target.send("a", CardApplication.Kind.QSL, requestId, email, TOKEN, sourceIp).block();
    }

    private static ApplicationEmailVerification.VerifiedReceipt verifyCode(ApplicationEmailVerification target,
        String requestId, String email, String token, String code) {
        return target.verify("a", CardApplication.Kind.QSL, requestId, email, token, code).block();
    }

    private static void status(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
