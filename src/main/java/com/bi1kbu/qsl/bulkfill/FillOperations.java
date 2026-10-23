package com.bi1kbu.qsl.bulkfill;

import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Serializes fill task transitions in the supported single Halo process. */
@Component
public class FillOperations {
    private Mono<Void> tail = Mono.empty();
    private volatile boolean ready;
    private volatile boolean uncertain;

    public void start() { ready = true; uncertain = false; }
    public void stop() { ready = false; }
    public boolean available() { return ready && !uncertain; }

    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) { previous = tail; tail = finished.asMono(); }
            return previous.then(Mono.defer(() -> available() ? operation.get()
                : Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "补空索引未就绪或写入结果待核对，请重启 Halo 后手动继续"))))
                .doFinally(signal -> finished.tryEmitEmpty()).cache();
        });
    }

    public <T> Mono<T> write(Mono<T> operation) {
        return operation.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "补空任务已变化，请刷新后操作", error);
            }
            uncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "补空写入结果待核对，请重启 Halo 后手动继续", error);
        });
    }
}
