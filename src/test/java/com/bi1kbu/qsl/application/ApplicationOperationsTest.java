package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import org.springframework.web.server.ResponseStatusException;

class ApplicationOperationsTest {
    @Test
    void applicationReservationAndOrdinaryCardWritesShareOneStockBoundary() throws Exception {
        var maintenance = new QslMaintenance();
        var cards = ApplicationTestSupport.cards(maintenance);
        var applications = new ApplicationOperations(maintenance, cards);
        applications.indexesReady();
        var cardSaved = Sinks.<Void>one();
        var reservationSaved = Sinks.<Void>one();
        var execution = new CopyOnWriteArrayList<String>();
        var creating = cards.run(() -> {
            execution.add("card-start");
            return cardSaved.asMono().doOnSuccess(ignored -> execution.add("card-saved"));
        }).toFuture();
        var applying = applications.run(() -> {
            execution.add("reserve-after-card");
            return reservationSaved.asMono().doOnSuccess(ignored -> execution.add("reserve-saved"));
        }).toFuture();
        var nextCard = cards.run(() -> {
            execution.add("card-after-reserve");
            return Mono.just("done");
        }).toFuture();
        assertThat(execution).containsExactly("card-start");
        assertThat(applying).isNotDone();
        cardSaved.tryEmitEmpty();
        creating.get(2, TimeUnit.SECONDS);
        assertThat(execution).containsExactly("card-start", "card-saved", "reserve-after-card");
        assertThat(nextCard).isNotDone();
        reservationSaved.tryEmitEmpty();
        applying.get(2, TimeUnit.SECONDS);
        assertThat(nextCard.get(2, TimeUnit.SECONDS)).isEqualTo("done");
        assertThat(execution).containsExactly("card-start", "card-saved", "reserve-after-card",
            "reserve-saved", "card-after-reserve");
    }

    @Test
    void uncertainReservationWriteAlsoStopsOrdinaryCardStockDecisions() {
        var maintenance = new QslMaintenance();
        var cards = ApplicationTestSupport.cards(maintenance);
        var applications = new ApplicationOperations(maintenance, cards);
        applications.indexesReady();
        assertThatThrownBy(() -> applications.run(() -> applications.write(
            Mono.<CardApplication>error(new IllegalStateException("save outcome unknown"))))
            .block(Duration.ofSeconds(2))).isInstanceOf(ResponseStatusException.class);
        var consumed = new AtomicBoolean();
        assertThatThrownBy(() -> cards.run(() -> {
            consumed.set(true);
            return Mono.just("must not run");
        }).block(Duration.ofSeconds(2))).isInstanceOf(ResponseStatusException.class);
        assertThat(consumed).isFalse();
        cards.indexesReady();
        applications.indexesReady();
        assertThat(applications.run(() -> Mono.just("rebuilt")).block(Duration.ofSeconds(2)))
            .isEqualTo("rebuilt");
    }

    @Test
    void timestampAndQueuePositionAreAssignedAtomicallyBeforeAnExpiryCanEnter() throws Exception {
        var operations = ApplicationTestSupport.operations();
        operations.indexesReady();
        var clock = mock(Clock.class);
        var receivedAt = Instant.parse("2026-11-18T23:59:58.999999999Z");
        var clockEntered = new CountDownLatch(1);
        var releaseClock = new CountDownLatch(1);
        var expiryStarted = new CountDownLatch(1);
        var expiryExecuted = new CountDownLatch(1);
        var timestampHoldsQueueLock = new AtomicBoolean();
        var execution = new CopyOnWriteArrayList<String>();
        when(clock.instant()).thenAnswer(ignored -> {
            timestampHoldsQueueLock.set(Thread.holdsLock(operations));
            clockEntered.countDown();
            if (!releaseClock.await(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release timestamp admission");
            }
            return receivedAt;
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var correction = executor.submit(() -> operations.runTimed(clock, admittedAt -> Mono.fromSupplier(() -> {
                execution.add("correction");
                return admittedAt;
            })).block(Duration.ofSeconds(2)));
            assertThat(clockEntered.await(2, TimeUnit.SECONDS)).isTrue();
            var expiry = executor.submit(() -> {
                expiryStarted.countDown();
                return operations.run(() -> Mono.fromSupplier(() -> {
                    execution.add("expiry");
                    expiryExecuted.countDown();
                    return "expired";
                })).block(Duration.ofSeconds(2));
            });
            assertThat(expiryStarted.await(2, TimeUnit.SECONDS)).isTrue();

            // This distinguishes atomic admission from sampling the time before acquiring the queue lock.
            assertThat(timestampHoldsQueueLock).isTrue();
            assertThat(expiryExecuted.getCount()).isEqualTo(1);
            assertThat(expiry.isDone()).isFalse();
            releaseClock.countDown();

            assertThat(correction.get(2, TimeUnit.SECONDS)).isEqualTo(receivedAt);
            assertThat(expiry.get(2, TimeUnit.SECONDS)).isEqualTo("expired");
            assertThat(execution).containsExactly("correction", "expiry");
        } finally {
            releaseClock.countDown();
            executor.shutdownNow();
            executor.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}
