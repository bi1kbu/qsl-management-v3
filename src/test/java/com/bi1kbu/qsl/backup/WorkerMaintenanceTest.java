package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;

import com.bi1kbu.qsl.bulkfill.FillOperations;
import com.bi1kbu.qsl.cardbuild.CardBuildOperations;
import com.bi1kbu.qsl.importlog.ImportOperations;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class WorkerMaintenanceTest {
    @ParameterizedTest
    @ValueSource(strings = {"import", "fill", "card"})
    void workersWaitBetweenRowsAndContinueOnlyAfterTheSnapshotLeaseEnds(String kind) {
        var gate = new QslMaintenance();
        var worker = worker(kind, gate);
        worker.start().run();
        var firstRow = Sinks.<String>one();
        var active = worker.background().apply(firstRow::asMono).toFuture();
        var drain = gate.begin("backup").toFuture();
        var nextRan = new AtomicBoolean();
        var next = worker.background().apply(() -> {
            nextRan.set(true);
            return Mono.just("next");
        }).toFuture();

        firstRow.tryEmitValue("first");

        assertThat(active).isCompletedWithValue("first");
        assertThat(drain).isCompleted();
        assertThat(next).isNotDone();
        assertThat(nextRan).isFalse();
        gate.finish("backup");
        assertThat(next).isCompletedWithValue("next");
        worker.stop().run();
    }

    @ParameterizedTest
    @ValueSource(strings = {"import", "fill", "card"})
    void stoppingAWaitingWorkerCannotRunTheOldTaskAfterMaintenanceEnds(String kind) {
        var gate = new QslMaintenance();
        var worker = worker(kind, gate);
        worker.start().run();
        gate.begin("backup").block();
        var ran = new AtomicBoolean();
        var waiting = worker.background().apply(() -> {
            ran.set(true);
            return Mono.just("old task");
        }).toFuture();

        worker.stop().run();

        assertThat(waiting).isCompletedWithValue(null);
        gate.finish("backup");
        worker.start().run();
        assertThat(ran).isFalse();
        assertThat(worker.background().apply(() -> Mono.just("new task")).block()).isEqualTo("new task");
        worker.stop().run();
    }

    @ParameterizedTest
    @ValueSource(strings = {"import", "fill", "card"})
    void stoppingDoesNotAbandonAnAlreadyAdmittedRowOrItsCompletionResult(String kind) {
        var gate = new QslMaintenance();
        var worker = worker(kind, gate);
        worker.start().run();
        var row = Sinks.<String>one();
        var active = worker.background().apply(row::asMono).toFuture();

        worker.stop().run();
        var drain = gate.begin("backup").toFuture();

        assertThat(active).isNotDone();
        assertThat(drain).isNotDone();
        row.tryEmitValue("finished");
        assertThat(active).isCompletedWithValue("finished");
        assertThat(drain).isCompleted();
    }

    private static Worker worker(String kind, QslMaintenance gate) {
        return switch (kind) {
            case "import" -> {
                var operations = new ImportOperations(gate);
                yield new Worker(operations::start, operations::stop, operations::background);
            }
            case "fill" -> {
                var operations = new FillOperations(gate);
                yield new Worker(operations::start, operations::stop, operations::background);
            }
            case "card" -> {
                var operations = new CardBuildOperations(gate);
                yield new Worker(operations::start, operations::stop, operations::background);
            }
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private record Worker(Runnable start, Runnable stop,
                          Function<Supplier<Mono<String>>, Mono<String>> background) { }
}
