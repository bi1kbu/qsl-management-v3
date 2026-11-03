package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Coordinates audit mutations in the supported single Halo process. */
@Component
public class AuditOperations {
    private final QslMaintenance maintenance;

    public AuditOperations(QslMaintenance maintenance) {
        this.maintenance = maintenance;
    }

    private Mono<Void> tail = Mono.empty();

    /** A cleanup owns a maintenance lease while its individual writes enter the audit queue. */
    public <T> Mono<T> background(Supplier<Mono<T>> operation) {
        return maintenance.background(operation);
    }

    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return maintenance.run(() -> Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) {
                previous = tail;
                tail = finished.asMono();
            }
            // An HTTP disconnect must not cancel a DB write between persistence and index updates.
            return previous.then(Mono.defer(operation))
                .doFinally(signal -> finished.tryEmitEmpty()).cache();
        }));
    }
}
