package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class QslMaintenanceTest {
    @Test
    void taskAdmissionExcludesOtherTasksWithoutClosingNormalBusiness() {
        var gate = new QslMaintenance();
        try (var ticket = gate.reserveTask("backup")) {
            assertThat(gate.isMaintaining()).isFalse();
            assertThat(gate.run(() -> Mono.just("open")).block()).isEqualTo("open");
            assertThatThrownBy(() -> gate.reserveTask("migration")).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> gate.reserveTask("backup")).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> gate.resumeTask("backup")).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> gate.begin("migration").block()).isInstanceOf(ResponseStatusException.class);
            assertThatThrownBy(() -> gate.restoreHold("migration").block()).isInstanceOf(ResponseStatusException.class);
            assertThat(gate.finishIfOwned("backup")).isFalse();
            assertThatThrownBy(() -> gate.reserveTask("migration")).isInstanceOf(ResponseStatusException.class);
        }
        try (var next = gate.reserveTask("migration")) {
            gate.begin("migration").block();
            gate.finish("migration");
        }
    }

    @Test
    void pausedTaskReclaimsAdmissionOnlyForItsOwnHoldAndTicketCloseKeepsBusinessClosed() {
        var gate = new QslMaintenance();
        gate.restoreHold("restore").block();
        assertThatThrownBy(() -> gate.reserveTask("restore")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> gate.resumeTask("migration")).isInstanceOf(ResponseStatusException.class);
        try (var ticket = gate.resumeTask("restore")) {
            gate.restoreHold("restore").block();
        }
        assertThat(gate.isMaintaining()).isTrue();
        try (var resumed = gate.resumeTask("restore")) {
            gate.finish("restore");
        }
    }

    @Test
    void delayedCloseCannotReleaseANewTicketEvenWhenTheOwnerNameIsReused() {
        var gate = new QslMaintenance();
        var previous = gate.reserveTask("backup");
        previous.close();
        try (var current = gate.reserveTask("backup")) {
            previous.close();
            assertThatThrownBy(() -> gate.reserveTask("migration")).isInstanceOf(ResponseStatusException.class);
        }
        try (var next = gate.reserveTask("migration")) {
            assertThat(gate.isMaintaining()).isFalse();
        }
    }

    @Test
    void taskTicketIsReleasedOnFailureAndReactiveCancellation() {
        var gate = new QslMaintenance();
        assertThatThrownBy(() -> {
            try (var ticket = gate.reserveTask("backup")) {
                throw new IllegalStateException("preparation failed");
            }
        }).hasMessage("preparation failed");
        var running = Mono.using(() -> gate.reserveTask("migration"),
            ticket -> Mono.never(), QslMaintenance.TaskLease::close).subscribe();
        assertThatThrownBy(() -> gate.reserveTask("backup")).isInstanceOf(ResponseStatusException.class);
        running.dispose();
        try (var next = gate.reserveTask("backup")) {
            assertThat(gate.isMaintaining()).isFalse();
        }
    }

    @Test
    void maintenanceWaitsForActiveWorkAndRejectsNewWork() {
        var gate = new QslMaintenance();
        var source = Sinks.<String>one();
        var active = gate.run(source::asMono).toFuture();
        var drain = gate.begin("backup").toFuture();
        assertThat(gate.isMaintaining()).isTrue();
        assertThat(drain).isNotDone();
        assertThatThrownBy(() -> gate.run(() -> Mono.just("new")).block())
            .isInstanceOfSatisfying(ResponseStatusException.class,
                error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
        source.tryEmitValue("done");
        assertThat(active).isCompletedWithValue("done");
        assertThat(drain).isCompleted();
        gate.finish("backup");
        assertThat(gate.run(() -> Mono.just("new")).block()).isEqualTo("new");
    }

    @Test
    void nestedWorkCanEnterAfterMaintenanceBegins() {
        var gate = new QslMaintenance();
        var trigger = Sinks.<Void>one();
        var active = gate.run(() -> trigger.asMono()
            .then(Mono.defer(() -> gate.run(() -> Mono.just("audit"))))).toFuture();
        var drain = gate.begin("backup").toFuture();
        trigger.tryEmitEmpty();
        assertThat(active).isCompletedWithValue("audit");
        assertThat(drain).isCompleted();
        gate.finish("backup");
    }

    @Test
    void disconnectDoesNotReleaseLeaseButCancelledDrainDoesNotUnlock() {
        var gate = new QslMaintenance();
        var source = Sinks.<String>one();
        var cancelled = new AtomicBoolean();
        var active = gate.run(() -> source.asMono().doOnCancel(() -> cancelled.set(true))).subscribe();
        active.dispose();
        var drain = gate.begin("backup").toFuture();
        assertThat(drain).isNotDone();
        drain.cancel(true);
        assertThat(gate.isMaintaining()).isTrue();
        assertThat(cancelled).isFalse();
        source.tryEmitValue("done");
        assertThat(gate.isMaintaining()).isTrue();
        gate.finish("backup");
        assertThat(gate.isMaintaining()).isFalse();
    }

    @Test
    void ownerControlsReleaseAndEarlyReleaseFailsWaitingBegin() {
        var gate = new QslMaintenance();
        var source = Sinks.<String>one();
        gate.run(source::asMono).subscribe();
        var drain = gate.begin("first").toFuture();
        assertThatThrownBy(() -> gate.begin("second").block()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> gate.finish("second")).isInstanceOf(IllegalStateException.class);
        assertThat(gate.isMaintaining()).isTrue();
        gate.finish("first");
        assertThat(drain).hasFailedWithThrowableThat().hasMessageContaining("ended before drain");
        source.tryEmitValue("done");
    }

    @Test
    void backgroundWaitsUntilMaintenanceIsReleased() {
        var gate = new QslMaintenance();
        gate.begin("backup").block();
        var started = new AtomicBoolean();
        var background = gate.background(() -> {
            started.set(true);
            return Mono.just("processed");
        }).toFuture();
        assertThat(started).isFalse();
        gate.finish("backup");
        assertThat(background).isCompletedWithValue("processed");
    }

    @Test
    void differentCoordinatorsShareMaintenanceAndAllowNestedAudit() {
        var gate = new QslMaintenance();
        var qso = new com.bi1kbu.qsl.qso.QsoOperations(gate);
        var audit = new com.bi1kbu.qsl.audit.AuditOperations(gate);
        qso.indexesReady();
        var trigger = Sinks.<Void>one();
        var work = qso.run(() -> trigger.asMono().then(Mono.defer(
            () -> audit.run(() -> Mono.just("audited"))))).toFuture();
        var drain = gate.begin("backup").toFuture();
        assertThatThrownBy(() -> audit.run(() -> Mono.just("other")).block())
            .isInstanceOf(ResponseStatusException.class);
        trigger.tryEmitEmpty();
        assertThat(work).isCompletedWithValue("audited");
        assertThat(drain).isCompleted();
        gate.finish("backup");
    }

    @Test
    void restoringTheSameHoldWaitsForItsExistingDrain() {
        var gate = new QslMaintenance();
        var work = Sinks.<Void>one();
        gate.run(work::asMono).subscribe();
        var original = gate.begin("restore").toFuture();
        var resumed = gate.restoreHold("restore").toFuture();

        assertThat(original).isNotDone();
        assertThat(resumed).isNotDone();
        work.tryEmitEmpty();
        assertThat(original).isCompleted();
        assertThat(resumed).isCompleted();
        gate.restoreHold("restore").block();
        gate.finish("restore");
    }

    @Test
    void restoringAHoldAlsoWaitsForItsCurrentOwnedWork() {
        var gate = new QslMaintenance();
        gate.begin("restore").block();
        gate.owned("restore", Mono::empty).block();
        var work = Sinks.<Void>one();
        gate.owned("restore", work::asMono).subscribe();
        var resumed = gate.restoreHold("restore").toFuture();
        assertThat(resumed).isNotDone();
        work.tryEmitEmpty();
        assertThat(resumed).isCompleted();
        gate.finish("restore");
    }

    @Test
    void delayedCleanupCannotReleaseAnotherOwnersHold() {
        var gate = new QslMaintenance();
        gate.begin("restore").block();
        assertThat(gate.finishIfOwned("restore")).isTrue();
        gate.begin("migration").block();
        var background = gate.background(() -> Mono.just("resumed")).toFuture();
        assertThat(gate.finishIfOwned("restore")).isFalse();
        assertThat(background).isNotDone();
        assertThat(gate.owned("migration", () -> Mono.just("held")).block()).isEqualTo("held");
        gate.finish("migration");
        assertThat(background).isCompletedWithValue("resumed");
        assertThat(gate.finishIfOwned("restore")).isFalse();
    }

    @Test
    void restoreHoldStaysActiveUntilOwnerFinishes() {
        var gate = new QslMaintenance();
        gate.restoreHold("restore").block();
        assertThat(gate.isMaintaining()).isTrue();
        assertThatThrownBy(() -> gate.run(() -> Mono.empty()).block())
            .isInstanceOf(ResponseStatusException.class);
        gate.finish("restore");
        assertThat(gate.isMaintaining()).isFalse();
        assertThatThrownBy(() -> gate.begin(" ").block()).isInstanceOf(IllegalArgumentException.class);
    }
}
