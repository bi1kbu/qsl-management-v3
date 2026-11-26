package com.bi1kbu.qsl.eqsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.CardOperations;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class EqslOperationsTest {
    @Test
    void cancellationKeepsWriteInFlightAndSerializesFollowingWork() {
        var operations = ready();
        var source = Sinks.<String>one();
        var cancelled = new AtomicBoolean();
        var subscriber = operations.run(() -> source.asMono().doOnCancel(() -> cancelled.set(true))).subscribe();
        subscriber.dispose();
        var next = operations.run(() -> Mono.just("next")).toFuture();
        assertThat(cancelled).isFalse();
        assertThat(next).isNotDone();
        source.tryEmitValue("written");
        assertThat(next).isCompletedWithValue("next");
    }

    @Test
    void unknownWriteFencesQueuedOperationsUntilIndexRebuild() {
        var operations = ready();
        var source = Sinks.<String>one();
        var first = operations.run(() -> operations.write(source.asMono())).toFuture();
        var started = new AtomicBoolean();
        var second = operations.run(() -> { started.set(true); return Mono.just("unsafe"); }).toFuture();
        source.tryEmitError(new IllegalStateException("unknown commit"));
        assertThat(first).hasFailedWithThrowableThat().hasMessageContaining("503");
        assertThat(second).hasFailedWithThrowableThat().hasMessageContaining("503");
        assertThat(started).isFalse();
        operations.indexesReady();
        assertThat(operations.run(() -> Mono.just("rebuilt")).block()).isEqualTo("rebuilt");
    }

    @Test
    void knownVersionConflictDoesNotFenceAndUnreadyIndexesCannotStartWork() {
        var operations = ready();
        assertThatThrownBy(() -> operations.run(() -> operations.write(Mono.error(
            new OptimisticLockingFailureException("stale")))).block()).hasMessageContaining("409");
        assertThat(operations.run(() -> Mono.just("next")).block()).isEqualTo("next");
        operations.indexesStopped();
        var started = new AtomicBoolean();
        assertThatThrownBy(() -> operations.run(() -> { started.set(true); return Mono.just("unsafe"); }).block())
            .hasMessageContaining("503");
        assertThat(started).isFalse();
    }

    @Test
    void sharesMaintenanceBoundaryWithoutWaitingForPhysicalInventoryQueue() {
        var maintenance = new QslMaintenance();
        var physical = new CardOperations(maintenance); physical.indexesReady();
        var electronic = new EqslOperations(maintenance); electronic.indexesReady();
        var pending = Sinks.<String>one();
        var physicalWork = physical.run(pending::asMono).toFuture();
        assertThat(electronic.run(() -> Mono.just("electronic")).block()).isEqualTo("electronic");
        var drain = maintenance.begin("backup").toFuture();
        assertThat(drain).isNotDone();
        assertThatThrownBy(() -> electronic.run(() -> Mono.just("new")).block()).hasMessageContaining("503");
        pending.tryEmitValue("physical");
        assertThat(physicalWork).isCompletedWithValue("physical");
        assertThat(drain).isCompleted();
        maintenance.finish("backup");
        assertThat(electronic.run(() -> Mono.just("resumed")).block()).isEqualTo("resumed");
    }

    private static EqslOperations ready() {
        var operations = new EqslOperations(new QslMaintenance());
        operations.indexesReady();
        return operations;
    }
}
