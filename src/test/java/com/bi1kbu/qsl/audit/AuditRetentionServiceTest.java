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

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Sort;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

class AuditRetentionServiceTest {
    private static final Instant NOW = Instant.parse("2026-11-01T00:01:00Z");
    private static final Actor ADMIN = new Actor("admin", true, false, true);
    private static final Actor OWNER = new Actor("owner", false, true, true);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AuditWriter writer = mock(AuditWriter.class);
    private final Clock clock = mock(Clock.class);
    private final com.bi1kbu.qsl.backup.QslMaintenance maintenance = new com.bi1kbu.qsl.backup.QslMaintenance();
    private final AuditOperations operations = new AuditOperations(maintenance);
    private final AuditRetentionService service = new AuditRetentionService(client, operations, writer, clock);
    private final Map<String, DailyAudit> days = new HashMap<>();
    private final List<AuditEvent> events = new ArrayList<>();
    private AuditRetention stored;
    private long version;

    @BeforeEach
    void storage() {
        when(clock.instant()).thenReturn(NOW);
        when(client.fetch(AuditRetention.class, AuditRetention.NAME)).thenAnswer(invocation ->
            Mono.fromSupplier(() -> copy(stored)));
        when(client.create(any(AuditRetention.class))).thenAnswer(invocation -> persist(invocation.getArgument(0)));
        when(client.update(any(AuditRetention.class))).thenAnswer(invocation -> persist(invocation.getArgument(0)));
        when(writer.append(any())).thenAnswer(invocation -> Mono.fromRunnable(() -> events.add(invocation.getArgument(0))));
        when(client.fetch(eq(DailyAudit.class), anyString())).thenAnswer(invocation ->
            Mono.fromSupplier(() -> days.get(invocation.getArgument(1))));
        when(client.delete(any(DailyAudit.class))).thenAnswer(invocation -> Mono.fromSupplier(() ->
            days.remove(((DailyAudit) invocation.getArgument(0)).getMetadata().getName())));
        when(client.listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> Flux.fromIterable(days.keySet().stream().sorted().toList()));
        service.start();
    }

    @AfterEach
    void stop() { service.stop(); }

    @Test
    void automaticCheckWaitsForMaintenanceBeforeReadingOrCleaning() {
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        maintenance.begin("backup").block();

        var waiting = service.dailyCheck().toFuture();

        assertThat(waiting).isNotDone();
        verify(client, never()).fetch(AuditRetention.class, AuditRetention.NAME);
        maintenance.finish("backup");
        assertThat(waiting).isCompleted();
        assertThat(stored).isNull();
    }

    @Test
    void stoppingAnAutomaticCheckWaitingForMaintenanceLeavesNoDelayedCleanup() {
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        maintenance.begin("backup").block();
        var waiting = service.dailyCheck().toFuture();

        service.stop();

        assertThat(waiting).isCompleted();
        maintenance.finish("backup");
        verify(client, never()).fetch(AuditRetention.class, AuditRetention.NAME);
        assertThat(stored).isNull();
    }

    @Test
    void defaultForeverDoesNotCreateConfigurationOrRunDeletion() {
        assertThat(service.get(ADMIN).block().policy().mode()).isEqualTo(AuditRetentionModels.Mode.FOREVER);
        assertThat(service.preview(ADMIN, new AuditRetentionModels.Policy(AuditRetentionModels.Mode.FOREVER, null))
            .block().keepFrom()).isNull();
        assertStatus(409, () -> service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(0L)).block());
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        service.dailyCheck().block();
        assertThat(stored).isNull();
        verify(client, never()).delete(any(DailyAudit.class));
    }

    @Test
    void periodIncludesTodayAndUsesUtcAtLocalMidnightAndLeapDay() {
        var input = policy(7);
        var preview = service.preview(ADMIN, input).block();
        assertThat(preview.keepFrom()).isEqualTo("2026-10-26");
        assertThat(service.preview(ADMIN, policy(1)).block().keepFrom()).isEqualTo("2026-11-01");
        when(clock.instant()).thenReturn(Instant.parse("2026-10-31T16:00:00Z"));
        assertThat(service.preview(ADMIN, policy(7)).block().keepFrom()).isEqualTo("2026-10-25");
        when(clock.instant()).thenReturn(Instant.parse("2024-03-01T00:00:00Z"));
        assertThat(service.preview(ADMIN, policy(2)).block().keepFrom()).isEqualTo("2024-02-29");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, 1000000, 2147483648L})
    void invalidDaysCannotBecomeDestructiveDefaults(long days) {
        assertStatus(400, () -> service.preview(ADMIN, policy(days)).block());
        assertStatus(400, () -> service.save(ADMIN, edit(0, days)).block());
        assertThat(stored).isNull();
    }

    @Test
    void nonAdminCannotReadPreviewChangeRecoverOrTriggerCleanup() {
        assertStatus(403, () -> service.get(OWNER).block());
        assertStatus(403, () -> service.preview(OWNER, policy(7)).block());
        assertStatus(403, () -> service.save(OWNER, edit(0, 7)).block());
        assertStatus(403, () -> service.retryAudit(OWNER).block());
        assertStatus(403, () -> service.cleanup(OWNER, new AuditRetentionModels.CleanupRequest(0L)).block());
        verify(client, never()).fetch(AuditRetention.class, AuditRetention.NAME);
    }

    @Test
    void policyChangeIsAuditedAndRejectsStaleVersionsOrStaleUtcPreview() {
        var result = service.save(ADMIN, edit(0, 7)).block();
        assertThat(result.policy()).isEqualTo(policy(7));
        assertThat(result.auditPending()).isFalse();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().changes()).containsExactly(new AuditEvent.Change("retentionDays", null, "7"));
        assertStatus(409, () -> service.save(ADMIN, edit(0, 30)).block());
        when(clock.instant()).thenReturn(NOW.plusSeconds(86400));
        assertStatus(409, () -> service.save(ADMIN, edit(result.version(), 30)).block());
        assertThat(stored.getSpec().days()).isEqualTo(7);
    }

    @Test
    void failedPolicyAuditKeepsOriginalIdentityAndDoesNotPretendItRolledBack() {
        when(writer.append(any())).thenReturn(Mono.error(new IllegalStateException("unavailable")));
        assertStatus(503, () -> service.save(ADMIN, edit(0, 7)).block());
        var pending = stored.getPendingAudit();
        var spec = stored.getSpec();
        assertThat(service.get(ADMIN).block().auditPending()).isTrue();
        assertStatus(409, () -> service.save(ADMIN, edit(version, 30)).block());
        assertStatus(409, () -> service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(version)).block());
        when(clock.instant()).thenReturn(NOW.plusSeconds(86400));
        when(writer.append(any())).thenAnswer(invocation -> Mono.fromRunnable(() -> events.add(invocation.getArgument(0))));
        service.retryAudit(ADMIN).block();
        assertThat(events).containsExactly(pending);
        assertThat(stored.getSpec()).isEqualTo(spec);
        assertThat(stored.getPendingAudit()).isNull();
    }

    @Test
    void cleanupRemovesWholeExpiredDocumentsWithoutChangingPolicyModificationInfo() {
        service.save(ADMIN, edit(0, 7)).block();
        var spec = stored.getSpec();
        seed("2026-10-24"); seed("2026-10-25"); seed("2026-10-26"); seed("2026-11-01");
        when(client.listAllNames(eq(DailyAudit.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just("audit-2026-10-24", "audit-2026-10-25"));
        var result = service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(version)).block();
        assertThat(result.lastCleanup().status()).isEqualTo(AuditRetention.Status.COMPLETED);
        assertThat(result.lastCleanup().deletedDocuments()).isEqualTo(2);
        assertThat(days.keySet()).containsExactlyInAnyOrder("audit-2026-10-26", "audit-2026-11-01");
        assertThat(stored.getSpec()).isEqualTo(spec);
        assertThat(events.getLast().action()).isEqualTo("CLEANUP");
    }

    @Test
    void outOfRangeDocumentIsNeverDeletedEvenIfIndexSuppliesIt() {
        service.save(ADMIN, edit(0, 1)).block(); seed("2026-11-01");
        assertStatus(503, () -> service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(version)).block());
        assertThat(stored.getLastCleanup().status()).isEqualTo(AuditRetention.Status.FAILED);
        assertThat(stored.getLastCleanup().deletedDocuments()).isZero();
        assertThat(days).hasSize(1);
        verify(client, never()).delete(any(DailyAudit.class));
    }

    @Test
    void deletionFailureKeepsCompletedCountAndCanBeCheckedAgain() {
        service.save(ADMIN, edit(0, 7)).block(); seed("2026-10-24"); seed("2026-10-25");
        when(client.delete(any(DailyAudit.class))).thenAnswer(invocation -> {
            DailyAudit day = invocation.getArgument(0);
            if (day.getSpec().date().equals(LocalDate.parse("2026-10-25"))) {
                return Mono.error(new IllegalStateException("deletion failed"));
            }
            return Mono.fromSupplier(() -> days.remove(day.getMetadata().getName()));
        });
        assertStatus(503, () -> service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(version)).block());
        assertThat(stored.getLastCleanup().status()).isEqualTo(AuditRetention.Status.FAILED);
        assertThat(stored.getLastCleanup().deletedDocuments()).isEqualTo(1);
        assertThat(days.keySet()).containsExactly("audit-2026-10-25");
    }

    @Test
    void completionAuditFailureDoesNotRunCompletionAgainOrLoseActualDeletedCount() {
        service.save(ADMIN, edit(0, 7)).block(); seed("2026-10-24");
        org.mockito.Mockito.clearInvocations(writer);
        when(writer.append(any())).thenReturn(Mono.error(new IllegalStateException("audit unavailable")));
        assertStatus(503, () -> service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(version)).block());
        verify(writer).append(any());
        assertThat(stored.getLastCleanup().status()).isEqualTo(AuditRetention.Status.COMPLETED);
        assertThat(stored.getLastCleanup().deletedDocuments()).isEqualTo(1);
        assertThat(stored.getPendingAudit().action()).isEqualTo("CLEANUP");
        assertThat(days).isEmpty();
    }

    @Test
    void dailyCheckRunsOnceAfterUtc0015() {
        service.save(ADMIN, edit(0, 7)).block(); seed("2026-10-24");
        service.dailyCheck().block();
        assertThat(stored.getLastCleanup()).isNull();
        when(clock.instant()).thenReturn(NOW.plusSeconds(3600));
        service.dailyCheck().block();
        var run = stored.getLastCleanup();
        assertThat(run.automatic()).isTrue();
        assertThat(run.actor()).isEqualTo("system:qsl-audit");
        service.dailyCheck().block();
        assertThat(stored.getLastCleanup()).isEqualTo(run);
    }

    @Test
    void appendDuringDeletionUsesCurrentShardAndPreservesOriginalOccurrence() throws Exception {
        service.save(ADMIN, edit(0, 7)).block(); seed("2026-10-24");
        var deletion = Sinks.<DailyAudit>one();
        when(client.delete(any(DailyAudit.class))).thenAnswer(invocation -> deletion.asMono()
            .doOnNext(day -> days.remove(day.getMetadata().getName())));
        when(client.create(any(DailyAudit.class))).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            DailyAudit day = invocation.getArgument(0);
            days.put(day.getMetadata().getName(), day);
            return day;
        }));
        var cleaning = service.cleanup(ADMIN, new AuditRetentionModels.CleanupRequest(version)).toFuture();
        var realWriter = new AuditWriter(client, operations, clock);
        var original = new AuditEvent("late", Instant.parse("2026-10-01T00:00:00Z"), "alice", "a",
            "Card", "card-a", "MAKE", List.of());
        var appending = realWriter.append(original).toFuture();
        assertThat(appending.isDone()).isFalse();
        deletion.tryEmitValue(days.get("audit-2026-10-24"));
        appending.get(3, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(cleaning.get(3, java.util.concurrent.TimeUnit.SECONDS).lastCleanup().status())
            .isEqualTo(AuditRetention.Status.COMPLETED);
        assertThat(days.values()).extracting(day -> day.getSpec().date()).containsExactly(LocalDate.parse("2026-11-01"));
        assertThat(days.values().iterator().next().getSpec().entries())
            .containsExactly(original.withRecordedAt(NOW));
    }

    private Mono<AuditRetention> persist(AuditRetention value) {
        return Mono.fromSupplier(() -> {
            var next = copy(value);
            next.getMetadata().setVersion(++version);
            stored = next;
            return copy(next);
        });
    }

    private static AuditRetention copy(AuditRetention value) {
        return value == null ? null : JsonUtils.jsonToObject(JsonUtils.objectToJson(value), AuditRetention.class);
    }

    private void seed(String date) {
        var day = new DailyAudit();
        day.setMetadata(RequestIdentity.metadata("audit-" + date));
        day.setSpec(new DailyAudit.Spec(LocalDate.parse(date), List.of()));
        days.put(day.getMetadata().getName(), day);
    }

    private static AuditRetentionModels.Policy policy(long days) {
        return new AuditRetentionModels.Policy(AuditRetentionModels.Mode.DAYS, days);
    }

    private static AuditRetentionModels.Edit edit(long version, long days) {
        return new AuditRetentionModels.Edit(version, LocalDate.parse("2026-11-01"), policy(days));
    }

    private static void assertStatus(int status, Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
