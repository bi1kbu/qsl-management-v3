package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.greaterThan;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ListResult;
import run.halo.app.extension.PageRequest;
import run.halo.app.extension.ReactiveExtensionClient;

class ApplicationCooldownTest {
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00.123456789Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationCooldown cooldown = new ApplicationCooldown(client, Clock.fixed(NOW, ZoneOffset.UTC));

    @ParameterizedTest
    @EnumSource(CardApplication.Kind.class)
    void querySeparatesKindsAndInstancesAndMatchesTheCallSubject(CardApplication.Kind kind) {
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenAnswer(call -> {
                var actual = call.<ListOptions>getArgument(1).getFieldSelector().query();
                var expected = ListOptions.builder().andQuery(equal("spec.callsignId", "other-instance"))
                    .andQuery(equal("spec.kind", kind.name())).andQuery(equal("callSubject", "BG1ABC"))
                    .andQuery(greaterThan("spec.submittedAt", "2026-12-07T09:55:00.123456789Z")).build();
                assertThat(actual).isEqualTo(expected.getFieldSelector().query());
                var page = call.<PageRequest>getArgument(2);
                assertThat(page.getPageSize()).isEqualTo(1);
                assertThat(page.getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "spec.submittedAt"));
                return Mono.just(new ListResult<CardApplication>(1, 1, 0, List.of()));
            });

        cooldown.requireReady("other-instance", input(kind, "BG1ABC/P", null), 5).block();
    }

    @ParameterizedTest
    @EnumSource(CardApplication.State.class)
    void everySavedStateCountsFromSubmissionRatherThanDecisionOrCompletion(CardApplication.State state) {
        var application = record(NOW.minusSeconds(299), state);
        result(application);
        assertThatThrownBy(() -> cooldown.requireReady("a", input(CardApplication.Kind.QSL, "BG1ABC", null), 5).block())
            .isInstanceOfSatisfying(ApplicationCooldownException.class, error -> {
                assertThat(error.getStatusCode().value()).isEqualTo(429);
                assertThat(error.retryAt()).isEqualTo(NOW.plusSeconds(1));
                assertThat(error.retryAfterSeconds()).isEqualTo(1);
            });
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void exactExpirationAndOlderSubmissionAreAllowed(long nanoseconds) {
        result(record(NOW.minusSeconds(300).plusNanos(nanoseconds), CardApplication.State.REJECTED));
        cooldown.requireReady("a", input(CardApplication.Kind.EYEBALL, "BG1ABC", null), 5).block();
    }

    @Test
    void oneNanosecondBeforeExpirationStillBlocksAndRoundsRetryAfterUp() {
        result(record(NOW.minusSeconds(300).plusNanos(1), CardApplication.State.COMPLETED));
        assertThatThrownBy(() -> cooldown.requireReady("a", input(CardApplication.Kind.EYEBALL, "BG1ABC", null), 5).block())
            .isInstanceOfSatisfying(ApplicationCooldownException.class, error -> {
                assertThat(error.retryAt()).isEqualTo(NOW.plusNanos(1));
                assertThat(error.retryAfterSeconds()).isEqualTo(1);
            });
    }

    @Test
    void zeroDisablesTheHistoryQuery() {
        cooldown.requireReady("a", input(CardApplication.Kind.EYEBALL, "BG1ABC", null), 0).block();
        verifyNoInteractions(client);
    }

    @Test
    void failuresAndInconsistentUnknownTimestampsDoNotBecomeAnEmptyHistory() {
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.error(new IllegalStateException("index unavailable")));
        assertThatThrownBy(() -> cooldown.requireReady("a", input(CardApplication.Kind.QSL, "BG1ABC", null), 5).block())
            .hasMessage("index unavailable");
        result(record(null, CardApplication.State.REJECTED));
        assertThatThrownBy(() -> cooldown.requireReady("a", input(CardApplication.Kind.QSL, "BG1ABC", null), 5).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("索引与记录不一致");
    }

    private void result(CardApplication application) {
        when(client.listBy(eq(CardApplication.class), any(ListOptions.class), any(PageRequest.class)))
            .thenReturn(Mono.just(new ListResult<>(1, 1, 1, List.of(application))));
    }

    private static CardApplication record(Instant submittedAt, CardApplication.State state) {
        var value = new CardApplication();
        value.setSpec(new CardApplication.Spec("a", CardApplication.Kind.EYEBALL, "BI1KBU", "BG1ABC/P",
            submittedAt, List.of(), null, null, null, null));
        value.setState(state);
        return value;
    }

    private static ApplicationSubmission input(CardApplication.Kind kind, String call, String subject) {
        return new ApplicationSubmission("request", "token", kind, call, List.of(), null, null, null, subject);
    }
}
