package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.qso.QsoOperations;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** Test JAR only: delegates all queue/index semantics to the unmodified product implementation. */
@Component
@Primary
public class M7TimedQsoOperations extends QsoOperations {
    public M7TimedQsoOperations(com.bi1kbu.qsl.backup.QslMaintenance maintenance) {
        super(maintenance);
    }

    private final ConcurrentLinkedQueue<Map<String, Object>> timings = new ConcurrentLinkedQueue<>();
    private volatile long until;

    public void startWindow() {
        timings.clear();
        until = System.nanoTime() + 180_000_000_000L;
    }

    public List<Map<String, Object>> snapshot() { return List.copyOf(timings); }

    @Override
    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return Mono.defer(() -> {
            long submitted = System.nanoTime();
            boolean sampled = submitted < until;
            return super.run(() -> {
                long entered = System.nanoTime();
                return operation.get().doFinally(signal -> {
                    long finished = System.nanoTime();
                    if (sampled && finished < until && timings.size() < 2000) {
                        timings.add(Map.of("completedAt", Instant.now(), "queueNanos", entered - submitted,
                            "activeNanos", finished - entered, "signal", signal.name()));
                    }
                });
            });
        });
    }
}
