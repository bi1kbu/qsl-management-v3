package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.card.CardOperations;
import java.time.Clock;
import java.time.Instant;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.AbstractExtension;

/** Serializes application decisions and duplicate checks in the supported single Halo process. */
@Component
public class ApplicationOperations {
    private final QslMaintenance maintenance;
    private final CardOperations cards;
    private Mono<Void> tail = Mono.empty();
    private volatile boolean ready;
    private volatile boolean uncertain;

    public ApplicationOperations(QslMaintenance maintenance, CardOperations cards) {
        this.maintenance = maintenance;
        this.cards = cards;
    }

    public void indexesReady() { ready = true; uncertain = false; }
    public void indexesStopped() { ready = false; }

    public <T> Mono<T> run(Supplier<Mono<T>> action) {
        return runTimed(Clock.systemUTC(), ignored -> action.get());
    }

    /** Accepting a valid correction and assigning its queue position share one server-time boundary. */
    <T> Mono<T> runTimed(Clock clock, Function<Instant, Mono<T>> action) {
        return maintenance.run(() -> Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            Instant admittedAt;
            synchronized (this) {
                admittedAt = clock.instant();
                previous = tail;
                tail = finished.asMono();
            }
            return previous.then(Mono.defer(() -> !ready || uncertain
                    ? Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "申请索引尚未就绪或写入结果待核对，请重启Halo重建索引后继续"))
                    : cards.run(() -> action.apply(admittedAt))))
                .doFinally(signal -> finished.tryEmitEmpty()).cache();
        }));
    }

    public <T extends AbstractExtension> Mono<T> write(Mono<T> result) {
        return result.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT,
                    "申请资料已修改或请求编号冲突，请重新读取后操作", error);
            }
            uncertain = true;
            cards.reservationWriteUncertain();
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "申请写入结果待核对，已暂停相关索引操作；请重启Halo后读取核对", error);
        });
    }
}
