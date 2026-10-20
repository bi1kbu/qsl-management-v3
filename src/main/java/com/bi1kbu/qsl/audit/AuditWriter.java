package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.retry.Retry;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class AuditWriter {
    public static final ZoneId ZONE = ZoneId.of("UTC");
    private final ReactiveExtensionClient client;
    private Mono<Void> tail = Mono.empty();

    public AuditWriter(ReactiveExtensionClient client) {
        this.client = client;
    }

    public static LocalDate dayOf(Instant instant) {
        return instant.atZone(ZONE).toLocalDate();
    }

    public static String dayName(LocalDate day) {
        return "audit-" + day;
    }

    public Mono<Void> append(AuditEvent event) {
        return Mono.defer(() -> {
            var finished = Sinks.<Void>one();
            Mono<Void> previous;
            synchronized (this) {
                previous = tail;
                tail = finished.asMono();
            }
            return previous.then(Mono.defer(() -> appendOnce(event)))
                .retryWhen(Retry.backoff(4, Duration.ofMillis(10))
                    .maxBackoff(Duration.ofMillis(100))
                    .filter(AuditWriter::versionConflict)
                    .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
                .onErrorMap(error -> error instanceof ResponseStatusException status
                    && status.getStatusCode().value() == 409 ? error
                    : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "日审计写入失败；写入业务请检查待补审计，重要读取未返回内容", error))
                .doFinally(signal -> finished.tryEmitEmpty())
                // Do not let a disconnected reader cancel an Extension write between DB/index updates.
                .cache();
        });
    }

    private Mono<Void> appendOnce(AuditEvent event) {
        LocalDate date = dayOf(event.occurredAt());
        String name = dayName(date);
        return client.fetch(DailyAudit.class, name).flatMap(day -> {
            var matching = day.getSpec().entries().stream()
                .filter(entry -> entry.id().equals(event.id())).findFirst();
            if (matching.isPresent()) {
                if (!matching.get().equals(event)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "审计事件编号已对应不同内容，须核对，不能覆盖原记录"));
                }
                return Mono.just(day);
            }
            var entries = new ArrayList<>(day.getSpec().entries());
            entries.add(event);
            day.setSpec(new DailyAudit.Spec(date, entries));
            return client.update(day);
        }).switchIfEmpty(Mono.defer(() -> {
            var day = new DailyAudit();
            day.setMetadata(RequestIdentity.metadata(name));
            day.setSpec(new DailyAudit.Spec(date, List.of(event)));
            return client.create(day);
        })).then();
    }

    private static boolean versionConflict(Throwable error) {
        // DuplicateNameException belongs to Halo's application, not its published plugin API.
        return error instanceof OptimisticLockingFailureException
            || error.getClass().getName().equals("run.halo.app.infra.exception.DuplicateNameException");
    }

}
