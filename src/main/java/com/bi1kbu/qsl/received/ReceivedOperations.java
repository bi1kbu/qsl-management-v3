package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Serializes receipt numbering, record writes and attachment-reference decisions in one Halo process. */
@Component
public class ReceivedOperations {
    private final QslMaintenance maintenance;

    public ReceivedOperations(QslMaintenance maintenance) {
        this.maintenance = maintenance;
    }

    private Mono<Void> tail = Mono.empty();
    private volatile boolean indexUncertain;
    private volatile boolean indexesReady;

    public void indexesReady() {
        indexUncertain = false;
        indexesReady = true;
    }

    public void indexesStopped() { indexesReady = false; }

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
                // Complete the storage operation even when the requesting client disconnects.
                .cache();
        }));
    }

    public <T> Mono<T> write(Mono<T> write) {
        return write.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "收到实物记录已修改，请重新读取", error);
            }
            if (error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "收到实物记录编号发生冲突，请重新读取", error);
            }
            // Halo 2.23.2 mutates the in-memory index before its DB transaction commits.
            indexUncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "收到实物写入结果待核对，已暂停实物索引操作；请重启 Halo 重建索引后重试原请求", error);
        });
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "收到实物索引尚未就绪或状态待核对，操作已暂停；请等待初始化或重启 Halo 重建索引后重试");
    }
}
