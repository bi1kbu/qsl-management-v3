package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.backup.QslMaintenance;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/** Orders explicit manual sends and reads, including after the requesting HTTP client disconnects. */
@Component
public class TeamMailOperations {
    private final QslMaintenance maintenance;
    private Mono<Void> tail = Mono.empty();
    private volatile boolean indexesReady;
    private volatile boolean indexUncertain;
    public TeamMailOperations(QslMaintenance maintenance) { this.maintenance = maintenance; }
    public void indexesReady() { indexesReady = true; indexUncertain = false; }
    public void indexesStopped() { indexesReady = false; }
    public <T> Mono<T> run(Supplier<Mono<T>> operation) {
        return maintenance.run(() -> Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) { previous = tail; tail = finished.asMono(); }
            return previous.then(Mono.defer(() -> !indexesReady || indexUncertain
                    ? Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "邮件发送暂不可用；保存结果待确认时，请重启 Halo 后查询原请求，勿重新发信"))
                    : operation.get()))
                .doFinally(signal -> finished.tryEmitEmpty()).cache();
        }));
    }
    public <T> Mono<T> write(Mono<T> write) {
        return write.onErrorMap(error -> {
            if (error instanceof OptimisticLockingFailureException || error instanceof DuplicateKeyException) {
                return new ResponseStatusException(HttpStatus.CONFLICT, "邮件记录已改变，请重新读取", error);
            }
            indexUncertain = true;
            return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "邮件保存结果待确认；请重启 Halo 后查询原请求，不得重新发信", error);
        });
    }
}
