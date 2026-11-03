package com.bi1kbu.qsl.qso;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Keeps QSO writes and pending-index reads consistent in the supported single Halo process. */
@Component
public class QsoOperations {
    private final QslMaintenance maintenance;

    public QsoOperations(QslMaintenance maintenance) {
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

    public Mono<Qso> write(Mono<Qso> write) {
        return write.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT,
                    "通联记录已被修改或请求编号冲突，请重新读取后操作", error);
            }
            // Halo 2.23.2 updates its in-memory index before committing the database write.
            indexUncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "通联写入结果待核对，已暂停通联及待补索引操作；请查询当前记录，并重启 Halo 重建索引后处理", error);
        });
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "通联索引尚未就绪或状态待核对；请等待初始化或重启 Halo 重建索引后处理");
    }
}
