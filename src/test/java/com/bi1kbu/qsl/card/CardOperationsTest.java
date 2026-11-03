package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class CardOperationsTest {
    @Test
    void unreadyOrStoppedIndexesRejectBeforeStartingOperation() {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        var started = new AtomicBoolean();

        assertUnavailable(() -> operations.run(() -> {
            started.set(true);
            return Mono.just("unexpected");
        }).block());
        assertThat(started).isFalse();

        operations.indexesReady();
        assertThat(operations.run(() -> Mono.just("ready")).block()).isEqualTo("ready");
        operations.indexesStopped();
        assertUnavailable(() -> operations.run(() -> {
            started.set(true);
            return Mono.just("unexpected");
        }).block());
        assertThat(started).isFalse();
    }

    @Test
    void laterOperationWaitsForSourceCompletion() {
        var operations = readyOperations();
        var source = Sinks.<String>one();
        var secondStarted = new AtomicBoolean();
        CompletableFuture<String> first = operations.run(source::asMono).toFuture();
        CompletableFuture<String> second = operations.run(() -> {
            secondStarted.set(true);
            return Mono.just("second");
        }).toFuture();

        assertThat(first).isNotDone();
        assertThat(second).isNotDone();
        assertThat(secondStarted).isFalse();
        assertThat(source.tryEmitValue("first")).isEqualTo(Sinks.EmitResult.OK);
        assertThat(first).isCompletedWithValue("first");
        assertThat(secondStarted).isTrue();
        assertThat(second).isCompletedWithValue("second");
    }

    @Test
    void disconnectDoesNotCancelWriteOrAllowNextOperationToOvertakeIt() {
        var operations = readyOperations();
        var source = Sinks.<String>one();
        var sourceCancelled = new AtomicBoolean();
        var sourceCompleted = new AtomicBoolean();
        var laterStarts = new AtomicInteger();
        var disconnected = operations.run(() -> source.asMono()
            .doOnCancel(() -> sourceCancelled.set(true))
            .doOnSuccess(value -> sourceCompleted.set(true))).subscribe();
        disconnected.dispose();
        var next = operations.run(() -> {
            laterStarts.incrementAndGet();
            return Mono.just("after write");
        }).toFuture();

        assertThat(sourceCancelled).isFalse();
        assertThat(sourceCompleted).isFalse();
        assertThat(next).isNotDone();
        assertThat(laterStarts).hasValue(0);
        source.tryEmitValue("persisted");
        assertThat(sourceCancelled).isFalse();
        assertThat(sourceCompleted).isTrue();
        assertThat(next).isCompletedWithValue("after write");
        assertThat(laterStarts).hasValue(1);
    }

    @Test
    void unknownWriteFailurePausesQueuedAndFutureIndexOperationsUntilRebuild() {
        var operations = readyOperations();
        var source = Sinks.<Card>one();
        var first = operations.run(() -> operations.write(source.asMono())).toFuture();
        var queuedStarted = new AtomicBoolean();
        var queued = operations.run(() -> {
            queuedStarted.set(true);
            return Mono.just("unexpected");
        }).toFuture();

        source.tryEmitError(new IllegalStateException("commit outcome unknown"));
        assertThat(first).hasFailedWithThrowableThat()
            .isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("503");
        assertThat(queued).hasFailedWithThrowableThat()
            .isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("503");
        assertThat(queuedStarted).isFalse();
        assertUnavailable(() -> operations.run(() -> Mono.just("unexpected")).block());
        operations.indexesReady();
        assertThat(operations.run(() -> Mono.just("rebuilt")).block()).isEqualTo("rebuilt");
    }

    @ParameterizedTest
    @MethodSource("knownWriteConflicts")
    void knownStorageConflictReturns409WithoutPausingIndexes(RuntimeException conflict) {
        var operations = readyOperations();

        assertThatThrownBy(() -> operations.run(() -> operations.write(Mono.error(conflict))).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(operations.run(() -> Mono.just("next")).block()).isEqualTo("next");
    }

    @Test
    void ordinaryBusinessConflictDoesNotPauseFollowingOperation() {
        var operations = readyOperations();

        assertThatThrownBy(() -> operations.run(() -> Mono.error(new ResponseStatusException(
            HttpStatus.CONFLICT, "QSO 已关联卡片"))).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThat(operations.run(() -> Mono.just("next")).block()).isEqualTo("next");
    }

    private static Stream<RuntimeException> knownWriteConflicts() {
        return Stream.of(new OptimisticLockingFailureException("stale storage version"),
            new DuplicateKeyException("duplicate current QSO or card name"));
    }

    private static CardOperations readyOperations() {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return operations;
    }

    private static void assertUnavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

}
