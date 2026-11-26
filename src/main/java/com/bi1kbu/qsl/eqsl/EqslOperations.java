package com.bi1kbu.qsl.eqsl;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Keeps electronic-card decisions independent of the physical-card inventory queue. */
@Component
public class EqslOperations {
    private final QslMaintenance maintenance;
    private Mono<Void> tail = Mono.empty();
    private volatile boolean indexesReady;
    private volatile boolean indexUncertain;

    public EqslOperations(QslMaintenance maintenance) { this.maintenance = maintenance; }

    public void indexesReady() { indexUncertain = false; indexesReady = true; }
    public void indexesStopped() { indexesReady = false; }

    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return maintenance.run(() -> Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) { previous = tail; tail = finished.asMono(); }
            return previous.then(Mono.defer(() -> !indexesReady || indexUncertain
                    ? Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "电子卡索引尚未就绪或写入结果待核对，请等待初始化或重启 Halo 后重试原请求"))
                    : operation.get()))
                .doFinally(signal -> finished.tryEmitEmpty()).cache();
        }));
    }

    public <T> Mono<T> write(Mono<T> write) {
        return write.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "电子卡记录已被修改或编号冲突，请重新读取", error);
            }
            // Halo changes the in-memory index before DB commit; an unknown result fences later decisions.
            indexUncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "电子卡写入结果待核对，已暂停索引操作；请重启 Halo 重建索引后重试原请求", error);
        });
    }
}
