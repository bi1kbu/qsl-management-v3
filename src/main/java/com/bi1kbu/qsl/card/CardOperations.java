package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Serializes card/stock writes and index-dependent decisions in one Halo process. */
@Component
public class CardOperations {
    private final QslMaintenance maintenance;

    public CardOperations(QslMaintenance maintenance) {
        this.maintenance = maintenance;
    }

    private Mono<Void> tail = Mono.empty();
    private volatile boolean indexUncertain;
    private volatile boolean indexesReady;

    public void indexesReady() {
        indexUncertain = false;
        indexesReady = true;
    }

    public void reservationWriteUncertain() { indexUncertain = true; }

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
                // A disconnected HTTP client must not cancel a DB write after its index changed.
                .cache();
        }));
    }

    public <T> Mono<T> write(Mono<T> write) {
        return write.onErrorMap(error -> {
            // An optimistic conflict occurs in the DB save, before Halo changes the index.
            if (error instanceof OptimisticLockingFailureException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "卡片或库存记录已被修改，请重新读取", error);
            }
            if (error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT,
                    "卡片、库存记录编号或 QSO 当前关联发生冲突，请重新读取", error);
            }
            // Halo 2.23.2 updates its in-memory index before the DB transaction commits.
            // An unknown write outcome must not allow a subsequent create to trust that index.
            indexUncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "卡片或库存写入结果待核对，已暂停卡片及库存索引操作；请重启 Halo 重建索引后重试原请求", error);
        });
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "卡片索引尚未就绪或状态待核对，操作已暂停；请等待初始化或重启 Halo 重建索引后重试");
    }
}
