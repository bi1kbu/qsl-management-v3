package com.bi1kbu.qsl.qso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class QsoOperationsTest {
    @Test
    void disconnectCannotCancelWriteOrLetAnotherEditOvertakeIt() {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var source = Sinks.<Qso>one();
        var cancelled = new AtomicBoolean();
        var nextStarted = new AtomicBoolean();
        var first = operations.run(() -> operations.write(source.asMono()
            .doOnCancel(() -> cancelled.set(true)))).subscribe();
        first.dispose();
        var next = operations.run(() -> {
            nextStarted.set(true);
            return Mono.just("next");
        }).toFuture();
        assertThat(cancelled).isFalse();
        assertThat(nextStarted).isFalse();
        assertThat(next).isNotDone();
        source.tryEmitValue(new Qso());
        assertThat(next).isCompletedWithValue("next");
        assertThat(cancelled).isFalse();
    }

    @Test
    void unknownWriteStopsQueuedQueriesUntilRebuildAndShutdownStopsNewWork() {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        assertStatus(503, () -> operations.run(() -> Mono.just("unready")).block());
        operations.indexesReady();
        var source = Sinks.<Qso>one();
        var first = operations.run(() -> operations.write(source.asMono())).toFuture();
        var started = new AtomicBoolean();
        var next = operations.run(() -> {
            started.set(true);
            return Mono.just("untrusted index");
        }).toFuture();
        source.tryEmitError(new IllegalStateException("outcome unknown"));
        assertThat(first).hasFailedWithThrowableThat().hasMessageContaining("503");
        assertThat(next).hasFailedWithThrowableThat().hasMessageContaining("503");
        assertThat(started).isFalse();
        operations.indexesReady();
        assertThat(operations.run(() -> Mono.just("rebuilt")).block()).isEqualTo("rebuilt");
        operations.indexesStopped();
        assertStatus(503, () -> operations.run(() -> Mono.just("stopped")).block());
    }

    @Test
    void versionConflictDoesNotPoisonFollowingOperations() {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        assertStatus(409, () -> operations.run(() -> operations.write(Mono.error(
            new OptimisticLockingFailureException("stale version")))).block());
        assertThat(operations.run(() -> Mono.just("usable")).block()).isEqualTo("usable");
    }

    @Test
    void contactEligibilityDoesNotWaitForTheQsoQueue() {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var gate = Sinks.<Void>empty();
        var holdingQueue = operations.run(gate::asMono).toFuture();
        try {
            var eligible = operations.readContactEligibility(() -> Mono.just(true)).toFuture();
            assertThat(eligible).isCompletedWithValue(true);
            assertThat(holdingQueue).isNotDone();
        } finally {
            gate.tryEmitEmpty();
        }
    }

    @Test
    void contactEligibilityStillRejectsUnavailableIndexesAndMaintenance() {
        var maintenance = new com.bi1kbu.qsl.backup.QslMaintenance();
        var operations = new QsoOperations(maintenance);
        var started = new AtomicBoolean();
        java.util.function.Supplier<Mono<Boolean>> query = () -> {
            started.set(true);
            return Mono.just(true);
        };
        assertStatus(503, () -> operations.readContactEligibility(query).block());
        assertThat(started).isFalse();
        operations.indexesReady();
        assertStatus(503, () -> operations.run(() -> operations.write(
            Mono.error(new IllegalStateException("outcome unknown")))).block());
        assertStatus(503, () -> operations.readContactEligibility(query).block());
        assertThat(started).isFalse();
        operations.indexesReady();
        operations.indexesStopped();
        assertStatus(503, () -> operations.readContactEligibility(query).block());
        assertThat(started).isFalse();
        operations.indexesReady();
        maintenance.begin("backup").block();
        try {
            assertStatus(503, () -> operations.readContactEligibility(query).block());
            assertThat(started).isFalse();
        } finally {
            maintenance.finish("backup");
        }
        assertThat(operations.readContactEligibility(query).block()).isTrue();
    }

    private static void assertStatus(int expected, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(expected));
    }
}
