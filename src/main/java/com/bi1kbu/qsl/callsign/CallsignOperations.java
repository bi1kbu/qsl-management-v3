package com.bi1kbu.qsl.callsign;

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

/** Serializes instance, default-activity and grant writes in the supported single Halo process. */
@Component
public class CallsignOperations {
    private final QslMaintenance maintenance;

    public CallsignOperations(QslMaintenance maintenance) {
        this.maintenance = maintenance;
    }

    private Mono<Void> tail = Mono.empty();
    private volatile boolean indexesReady;
    private volatile boolean indexUncertain;

    public void indexesReady() {
        indexesReady = true;
        indexUncertain = false;
    }

    public void indexesStopped() {
        indexesReady = false;
    }

    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return maintenance.run(() -> Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) {
                previous = tail;
                tail = finished.asMono();
            }
            return previous.then(Mono.defer(() -> !indexesReady || indexUncertain
                    ? Mono.error(unavailable()) : operation.get()))
                .doFinally(signal -> finished.tryEmitEmpty())
                // Cancellation must not interrupt Halo between index and database updates.
                .cache();
        }));
    }

    public <T extends AbstractExtension> Mono<T> write(Mono<T> write) {
        return write.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT,
                    "呼号资料已被修改或请求编号冲突，请重新读取后操作", error);
            }
            // Halo 2.23.2 updates its in-memory index before committing the database write.
            indexUncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "呼号资料的保存结果待确认。请联系管理员重启 Halo，再核对当前资料后继续", error);
        });
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "呼号资料暂不可用，请稍后重试。如果持续失败，请联系管理员重启 Halo");
    }
}
