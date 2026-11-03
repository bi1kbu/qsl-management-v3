package com.bi1kbu.qsl.received;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class ReceivedOperationsTest {
    @Test
    void serializesUntilCompletionEvenAfterClientDisconnects() {
        var gate = ready();
        var source = Sinks.<String>one();
        var cancelled = new AtomicBoolean();
        var disconnected = gate.run(() -> source.asMono().doOnCancel(() -> cancelled.set(true))).subscribe();
        disconnected.dispose();
        var started = new AtomicBoolean();
        var second = gate.run(() -> {
            started.set(true);
            return Mono.just("second");
        }).toFuture();
        assertThat(started).isFalse();
        assertThat(cancelled).isFalse();
        source.tryEmitValue("stored");
        assertThat(second).isCompletedWithValue("second");
        assertThat(cancelled).isFalse();
    }

    @Test
    void unreadyStoppedAndUnknownWriteResultBlockIndexDecisionsUntilRebuilt() {
        var gate = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        assertStatus(503, () -> gate.run(() -> Mono.just("unexpected")).block());
        gate.indexesReady();
        var source = Sinks.<String>one();
        var first = gate.run(() -> gate.write(source.asMono())).toFuture();
        var queuedStarted = new AtomicBoolean();
        var queued = gate.run(() -> {
            queuedStarted.set(true);
            return Mono.just("unexpected");
        }).toFuture();
        source.tryEmitError(new IllegalStateException("unknown DB outcome"));
        assertThat(first).hasFailedWithThrowableThat().isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
        assertThat(queued).hasFailedWithThrowableThat().isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
        assertThat(queuedStarted).isFalse();
        gate.indexesReady();
        assertThat(gate.run(() -> Mono.just("rebuilt")).block()).isEqualTo("rebuilt");
        gate.indexesStopped();
        assertStatus(503, () -> gate.run(() -> Mono.just("unexpected")).block());
    }

    @Test
    void knownConflictsDoNotPauseFollowingOperations() {
        var gate = ready();
        for (var conflict : java.util.List.of(new DuplicateKeyException("duplicate number"),
            new OptimisticLockingFailureException("stale"))) {
            assertStatus(409, () -> gate.run(() -> gate.write(Mono.error(conflict))).block());
            assertThat(gate.run(() -> Mono.just("next")).block()).isEqualTo("next");
        }
    }

    private static ReceivedOperations ready() {
        var gate = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        gate.indexesReady();
        return gate;
    }

    private static void assertStatus(int status, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(status));
    }
}
