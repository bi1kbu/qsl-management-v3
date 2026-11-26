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
                        "共享资料暂不可用，请稍后重试。如果持续失败，请联系管理员重启 Halo"))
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
                "共享资料的保存结果待确认。请联系管理员重启 Halo，再打开原记录核对后继续", error);
        });
    }
}
