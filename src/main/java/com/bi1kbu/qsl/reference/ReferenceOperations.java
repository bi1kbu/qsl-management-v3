package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.AbstractExtension;

/** Serializes shared value deduplication in the supported single Halo process. */
@Component
public class ReferenceOperations {
    private final QslMaintenance maintenance;

    public ReferenceOperations(QslMaintenance maintenance) {
        this.maintenance = maintenance;
    }

    private Mono<Void> tail = Mono.empty();
    private volatile boolean ready;
    private volatile boolean uncertain;

    public void indexesReady() { ready = true; uncertain = false; }
    public void indexesStopped() { ready = false; }

    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return maintenance.run(() -> Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) {
                previous = tail;
                tail = finished.asMono();
            }
            return previous.then(Mono.defer(() -> !ready || uncertain
                    ? Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "共享资料索引尚未就绪或写入结果待核对；请重启 Halo 重建索引后继续"))
                    : operation.get()))
                .doFinally(signal -> finished.tryEmitEmpty()).cache();
        }));
    }

    public <T extends AbstractExtension> Mono<T> write(Mono<T> write) {
        return write.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "共享资料已修改，请重新读取后操作", error);
            }
            uncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "共享资料写入结果待核对，已暂停相关索引操作；请重启 Halo 重建索引后读取核对并继续", error);
        });
    }
}
