package com.bi1kbu.qsl.teammail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class TeamMailOperationsTest {
    @Test void disconnectedHttpStillHoldsMaintenanceLeaseUntilAttemptFinishes() {
        var maintenance = new QslMaintenance();
        var operations = new TeamMailOperations(maintenance); operations.indexesReady();
        var result = Sinks.<String>one();
        var finished = new AtomicBoolean();
        var first = operations.run(result::asMono).subscribe();
        first.dispose();
        try (var task = maintenance.reserveTask("backup")) {
            maintenance.begin("backup").subscribe(ignored -> { }, failure -> { throw new AssertionError(failure); }, () -> finished.set(true));
            assertThat(finished).isFalse();
            result.tryEmitValue("sent");
            assertThat(finished).isTrue();
            maintenance.finish("backup");
        }
        assertThat(operations.run(() -> Mono.just("readable")).block(Duration.ofSeconds(2))).isEqualTo("readable");
    }

    @Test void uncertainWritesBlockFurtherSendingUntilIndexesAreRebuilt() {
        var operations = new TeamMailOperations(new QslMaintenance()); operations.indexesReady();
        assertThatThrownBy(() -> operations.run(() -> operations.write(Mono.error(new IllegalStateException("storage failure"))))
            .block(Duration.ofSeconds(2))).isInstanceOf(ResponseStatusException.class);
        var invoked = new AtomicBoolean();
        assertThatThrownBy(() -> operations.run(() -> { invoked.set(true); return Mono.just("send"); }).block(Duration.ofSeconds(2)))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(invoked).isFalse();
        operations.indexesReady();
        assertThat(operations.run(() -> Mono.just("readable")).block(Duration.ofSeconds(2))).isEqualTo("readable");
    }
}
