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
import static run.halo.app.extension.index.query.QueryFactory.equal;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class AuditWriterTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final Clock clock = mock(Clock.class);
    private final AuditWriter service = new AuditWriter(client, new AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()), clock);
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
        when(client.listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> Flux.defer(() -> {
                ListOptions requested = invocation.getArgument(1);
                return Flux.fromStream(days.values().stream().filter(day -> {
                    String date = day.getSpec().date().toString();
                    if (requested.equals(ListOptions.builder().andQuery(equal("spec.date", date)).build())) {
                        return true;
                    }
                    return day.getSpec().entries().stream().anyMatch(event -> requested.equals(ListOptions.builder()
                        .andQuery(equal("spec.date", date)).andQuery(equal("eventIds", event.id())).build()));
                }).map(day -> day.getMetadata().getName()).sorted(Comparator.reverseOrder()));
            }));
    }

    @Test
    void capacityRollsAndRetryFindsEventInEarlierSealedShard() {
        var expected = new ArrayList<AuditEvent>();
        for (int index = 0; index < 65; index++) {
            var entry = event("capacity-" + index, "a", TIME);
            expected.add(entry);
            service.append(entry).block();
        }
        assertThat(days.values()).extracting(day -> day.getSpec().entries().size())
            .containsExactlyInAnyOrder(64, 1);
        service.append(expected.getFirst()).block();
        assertStatus(409, () -> service.append(event("capacity-0", "b", TIME)).block());
        assertThat(allEvents()).containsExactlyElementsOf(expected);
    }

    @Test
    void existingLargerRollingShardRemainsUnchangedWhenTheLimitIsReduced() {
        var original = new ArrayList<AuditEvent>();
        for (int index = 0; index < 256; index++) {
            original.add(event("previous-capacity-" + index, "a", TIME));
        }
        var old = new DailyAudit();
        String name = "audit-" + DATE + "-0000000001";
        old.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata(name));
        old.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE), original));
        persist(old);
        String before = JsonUtils.objectToJson(days.get(name));
        service.append(original.getFirst()).block();
        var next = event("new-limit", "a", TIME);
        service.append(next).block();
        service.append(original.getLast()).block();
        assertThat(days).hasSize(2);
        assertThat(JsonUtils.objectToJson(days.get(name))).isEqualTo(before);
        original.add(next);
        assertThat(allEvents()).containsExactlyElementsOf(original);
    }

    @Test
    void utf8BytesRollBeforeCountAndOversizedEventStaysCompleteAlone() {
        var text = "中文".repeat(110_000);
        var first = new AuditEvent("bytes-a", TIME, "alice", "a", "Qso", "a", "EDIT",
            List.of(new AuditEvent.Change("comment", null, text)));
        var second = new AuditEvent("bytes-b", TIME, "alice", "a", "Qso", "b", "EDIT", first.changes());
        service.append(first).block();
        service.append(second).block();
        assertThat(days).hasSize(2);
        assertThat(days.values()).allSatisfy(day -> assertThat(JsonUtils.objectToJson(day)
            .getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(1024 * 1024));
        var huge = new AuditEvent("huge", TIME, "alice", "a", "Qso", "c", "EDIT",
            List.of(new AuditEvent.Change("comment", null, text.repeat(2))));
        service.append(huge).block();
        service.append(event("after-huge", "a", TIME)).block();
        assertThat(days).hasSize(4);
        assertThat(allEvents()).containsExactly(first, second, huge, event("after-huge", "a", TIME));
    }

    @Test
    void legacyDayIsPreservedAndItsEventsRemainIdempotent() {
        var original = event("legacy", "a", TIME);
        var legacy = new DailyAudit();
        legacy.setMetadata(com.bi1kbu.qsl.api.RequestIdentity.metadata("audit-" + DATE));
        legacy.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE), List.of(original)));
        persist(legacy);
        String before = JsonUtils.objectToJson(days.get("audit-" + DATE));
        service.append(original).block();
        service.append(event("new", "a", TIME)).block();
        assertThat(days).hasSize(2);
        assertThat(JsonUtils.objectToJson(days.get("audit-" + DATE))).isEqualTo(before);
        assertThat(allEvents()).containsExactly(original, event("new", "a", TIME));
    }

    private List<AuditEvent> allEvents() {
        return days.values().stream().sorted(Comparator.comparing(day -> day.getMetadata().getName()))
            .flatMap(day -> day.getSpec().entries().stream()).map(event -> event.withRecordedAt(null)).toList();
    }

    @Test
    void midnightUsesUtcCalendarAndRetainsOriginalInstant() {
        var before = event("before", "a", TIME.minusSeconds(1));
        var after = event("after", "a", TIME);
        when(clock.instant()).thenReturn(before.occurredAt());
        service.append(before).block();
        when(clock.instant()).thenReturn(after.occurredAt());
        service.append(after).block();
        assertThat(days.values()).extracting(day -> day.getSpec().date().toString())
            .containsExactlyInAnyOrder("2026-10-17", "2026-10-18");
        assertThat(events("2026-10-17")).containsExactly(before);
        assertThat(events("2026-10-18")).containsExactly(after);
    }

    @Test
    void shanghaiMidnightDoesNotSplitTheUtcDay() {
        var before = event("before", "a", Instant.parse("2026-10-17T15:59:59Z"));
        var after = event("after", "a", Instant.parse("2026-10-17T16:00:00Z"));
        when(clock.instant()).thenReturn(before.occurredAt());
        service.append(before).block();
        when(clock.instant()).thenReturn(after.occurredAt());
        service.append(after).block();
        assertThat(days.values()).extracting(day -> day.getSpec().date().toString()).containsExactly("2026-10-17");
        assertThat(events("2026-10-17")).containsExactly(before, after);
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
        assertThat(days.values()).extracting(day -> day.getSpec().date().toString()).containsExactly("2026-10-18");
        assertThat(events("2026-10-18")).containsExactly(nextDay, pending);
        assertThat(onlyDay(DATE).getSpec().entries().getLast().recordedAt()).isEqualTo(TIME);
    }

    @Test
    void retriesDeduplicateExactEventWithoutReplacingAnotherPayload() {
        var event = event("one", "a", TIME);
        service.append(event).block();
        service.append(event).block();
        assertThat(events(DATE)).containsExactly(event);
        assertStatus(409, () -> service.append(event("one", "b", TIME)).block());
        assertThat(events(DATE)).containsExactly(event);
        verify(client, never()).update(any(DailyAudit.class));
    }

    @Test
    void optimisticConflictRereadsAndRetainsConcurrentEntry() {
        service.append(event("first", "a", TIME)).block();
        var attempts = new AtomicInteger();
        var concurrent = event("concurrent", "b", TIME);
        when(client.update(any(DailyAudit.class))).thenAnswer(invocation -> Mono.defer(() -> {
            if (attempts.getAndIncrement() == 0) {
                var day = onlyDay(DATE);
                day.setSpec(new DailyAudit.Spec(LocalDate.parse(DATE),
                    List.of(event("first", "a", TIME), concurrent)));
                return Mono.error(new OptimisticLockingFailureException("concurrent append"));
            }
            return Mono.just(persist(invocation.getArgument(0)));
        }));
        var ours = event("ours", "a", TIME);
        service.append(ours).block();
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(events(DATE)).containsExactly(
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
        assertThat(events(DATE)).containsExactly(
            event("first", "a", TIME), event);
    }

    private DailyAudit onlyDay(String date) {
        var matching = days.values().stream().filter(day -> day.getSpec().date().toString().equals(date)).toList();
        assertThat(matching).hasSize(1);
        return matching.getFirst();
    }

    private List<AuditEvent> events(String date) {
        return onlyDay(date).getSpec().entries().stream().map(item -> item.withRecordedAt(null)).toList();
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
