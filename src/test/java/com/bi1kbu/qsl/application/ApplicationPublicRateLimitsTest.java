package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ApplicationPublicRateLimitsTest {
    private final RateLimiterRegistry registry = RateLimiterRegistry.ofDefaults();
    private final Clock clock = mock(Clock.class);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-11T00:00:00Z"));
    private final ApplicationPublicRateLimits limits = new ApplicationPublicRateLimits(registry, clock, 100);

    @BeforeEach
    void clock() { when(clock.instant()).thenAnswer(call -> now.get()); }

    @Test
    void queriesHaveThirtyPermitsAndNewApplicationsAndCorrectionsShareFiveWritePermits() {
        IntStream.range(0, 30).forEach(i -> limits.requireQuery("192.0.2.1"));
        status(429, () -> limits.requireQuery("192.0.2.1"));
        IntStream.range(0, 5).forEach(i -> limits.requireWrite("192.0.2.1"));
        status(429, () -> limits.requireWrite("192.0.2.1"));
        limits.requireQuery("192.0.2.2");
        limits.requireWrite("192.0.2.2");
        now.updateAndGet(value -> value.plusSeconds(60));
        limits.requireQuery("192.0.2.1");
        limits.requireWrite("192.0.2.1");
    }

    @Test
    void sendingRequiresBothTheEmailAndIpBudgetsAndExactlySixtySecondsBetweenSends() {
        limits.requireCodeSend("192.0.2.1", "Visitor@example.invalid");
        status(429, () -> limits.requireCodeSend("192.0.2.2", "visitor@example.invalid"));
        status(429, () -> limits.requireCodeSend("192.0.2.1", "another@example.invalid"));
        now.updateAndGet(value -> value.plusMillis(59_999));
        status(429, () -> limits.requireCodeSend("192.0.2.1", "Visitor@example.invalid"));
        now.updateAndGet(value -> value.plusMillis(1));
        limits.requireCodeSend("192.0.2.1", "Visitor@example.invalid");
    }

    @Test
    void anIdleFixedWindowBoundaryDoesNotPermitTwoSendsLessThanSixtySecondsApart() {
        limits.requireCodeSend("192.0.2.1", "visitor@example.invalid");
        now.updateAndGet(value -> value.plusMillis(119_999));
        limits.requireCodeSend("192.0.2.1", "visitor@example.invalid");
        now.updateAndGet(value -> value.plusMillis(2));
        status(429, () -> limits.requireCodeSend("192.0.2.1", "visitor@example.invalid"));
    }

    @Test
    void capacityProtectsExistingLimitsAndExpiredKeysAreReclaimed() {
        var bounded = new ApplicationPublicRateLimits(registry, clock, 2);
        IntStream.range(0, 30).forEach(i -> bounded.requireQuery("192.0.2.1"));
        bounded.requireQuery("192.0.2.2");
        status(503, () -> bounded.requireQuery("192.0.2.3"));
        status(429, () -> bounded.requireQuery("192.0.2.1"));
        assertThat(registry.getAllRateLimiters()).hasSize(2);
        now.updateAndGet(value -> value.plusSeconds(60));
        bounded.requireQuery("192.0.2.3");
        assertThat(registry.getAllRateLimiters()).hasSize(1);
    }

    @Test
    void closingOnlyRemovesThisPluginsKeysFromTheSharedRegistry() {
        registry.rateLimiter("halo-native-example");
        limits.requireQuery("192.0.2.1");
        limits.requireCodeSend("192.0.2.1", "visitor@example.invalid");
        limits.close();
        assertThat(registry.getAllRateLimiters()).extracting(value -> value.getName())
            .containsExactly("halo-native-example");
    }

    private static void status(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
