package com.bi1kbu.qsl.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class AuditWriterTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final Clock clock = mock(Clock.class);
    private final AuditWriter service = new AuditWriter(client, new AuditOperations(), clock);
    private final Map<String, DailyAudit> days = new HashMap<>();
    private static final String DATE = "2026-10-18";
    private static final Instant TIME = Instant.parse("2026-10-18T00:00:00Z");

    @BeforeEach
    void storage() {
        when(clock.instant()).thenReturn(TIME);
        when(client.fetch(eq(DailyAudit.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(days.get(invocation.getArgument(1)))));
        when(client.create(any(DailyAudit.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0))));
        when(client.update(any(DailyAudit.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0))));
    }

    @Test
    void midnightUsesUtcCalendarAndRetainsOriginalInstant() {
        var before = event("before", "a", TIME.minusSeconds(1));
        var after = event("after", "a", TIME);
        when(clock.instant()).thenReturn(before.occurredAt());
        service.append(before).block();
        when(clock.instant()).thenReturn(after.occurredAt());
        service.append(after).block();
        assertThat(days.keySet()).containsExactlyInAnyOrder("audit-2026-10-17", "audit-2026-10-18");
        assertThat(events("audit-2026-10-17")).containsExactly(before);
        assertThat(events("audit-2026-10-18")).containsExactly(after);
    }

    @Test
    void shanghaiMidnightDoesNotSplitTheUtcDay() {
        var before = event("before", "a", Instant.parse("2026-10-17T15:59:59Z"));
        var after = event("after", "a", Instant.parse("2026-10-17T16:00:00Z"));
        when(clock.instant()).thenReturn(before.occurredAt());
        service.append(before).block();
        when(clock.instant()).thenReturn(after.occurredAt());
        service.append(after).block();
        assertThat(days.keySet()).containsExactly("audit-2026-10-17");
        assertThat(events("audit-2026-10-17")).containsExactly(before, after);
    }

    @Test
    void retryAfterUtcMidnightAppendsToCurrentDayRetainingOriginalOccurrence() {
        var pending = event("pending", "a", TIME.minusSeconds(1));
        when(client.create(any(DailyAudit.class))).thenReturn(Mono.error(
            new IllegalStateException("storage unavailable before commit")));
        when(clock.instant()).thenReturn(TIME.minusSeconds(1));
        assertStatus(503, () -> service.append(pending).block());
        when(clock.instant()).thenReturn(TIME);
        assertThat(days).isEmpty();
        when(client.create(any(DailyAudit.class))).thenAnswer(invocation ->
            Mono.fromSupplier(() -> persist(invocation.getArgument(0))));
        var nextDay = event("next-day", "a", TIME);
        service.append(nextDay).block();
        service.append(pending).block();
        service.append(pending).block();
        assertThat(days.keySet()).containsExactly("audit-2026-10-18");
        assertThat(events("audit-2026-10-18")).containsExactly(nextDay, pending);
        assertThat(days.get("audit-2026-10-18").getSpec().entries().getLast().recordedAt()).isEqualTo(TIME);
    }

    @Test
    void retriesDeduplicateExactEventWithoutReplacingAnotherPayload() {
        var event = event("one", "a", TIME);
        service.append(event).block();
        service.append(event).block();
        assertThat(events("audit-" + DATE)).containsExactly(event);
        assertStatus(409, () -> service.append(event("one", "b", TIME)).block());
        assertThat(events("audit-" + DATE)).containsExactly(event);
        verify(client, never()).update(any(DailyAudit.class));
    }

    @Test
    void optimisticConflictRereadsAndRetainsConcurrentEntry() {
        service.append(event("first", "a", TIME)).block();
        var attempts = new AtomicInteger();
        var concurrent = event("concurrent", "b", TIME);
        when(client.update(any(DailyAudit.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (attempts.getAndIncrement() == 0) {
                var day = days.get("audit-" + DATE);
                day.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE),
                    List.of(event("first", "a", TIME), concurrent)));
                return Mono.error(new OptimisticLockingFailureException("concurrent append"));
            }
            return Mono.just(persist(invocation.getArgument(0)));
        }));
        var ours = event("ours", "a", TIME);
        service.append(ours).block();
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(events("audit-" + DATE)).containsExactly(
            event("first", "a", TIME), concurrent, ours);
    }

    @Test
    void versionRetriesAreBoundedAndUnknownFailuresAreNotRetried() {
        service.append(event("first", "a", TIME)).block();
        var attempts = new AtomicInteger();
        when(client.update(any(DailyAudit.class))).thenAnswer(invocation -> Mono.defer(() -> {
            attempts.incrementAndGet();
            return Mono.error(new OptimisticLockingFailureException("busy"));
        }));
        assertStatus(503, () -> service.append(event("second", "a", TIME)).block());
        assertThat(attempts.get()).isEqualTo(5);
        attempts.set(0);
        when(client.update(any(DailyAudit.class))).thenAnswer(invocation -> Mono.defer(() -> {
            attempts.incrementAndGet();
            return Mono.error(new IllegalStateException("disk failed"));
        }));
        assertStatus(503, () -> service.append(event("second", "a", TIME)).block());
        assertThat(attempts.get()).isEqualTo(1);
    }

    @Test
    void lostAcknowledgementCanBeRetriedWithoutDuplicate() {
        service.append(event("first", "a", TIME)).block();
        var event = event("second", "a", TIME);
        when(client.update(any(DailyAudit.class))).thenAnswer(invocation -> {
            persist(invocation.getArgument(0));
            return Mono.error(new IllegalStateException("response lost after commit"));
        });
        assertStatus(503, () -> service.append(event).block());
        service.append(event).block();
        assertThat(events("audit-" + DATE)).containsExactly(
            event("first", "a", TIME), event);
    }

    private List<AuditEvent> events(String name) {
        return days.get(name).getSpec().entries().stream().map(item -> item.withRecordedAt(null)).toList();
    }

    private static AuditEvent event(String id, String scope, Instant at) {
        return new AuditEvent(id, at, "alice", scope, "Card", "card-" + id, "RELEASE",
            List.of(new AuditEvent.Change("released", "false", "true")));
    }

    private DailyAudit persist(DailyAudit day) {
        days.put(day.getMetadata().getName(), copy(day));
        return copy(day);
    }

    private static DailyAudit copy(DailyAudit day) {
        return day == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(day), DailyAudit.class);
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
