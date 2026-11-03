package com.bi1kbu.qsl.audit;

import static run.halo.app.extension.index.query.QueryFactory.equal;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.ListOptions;
import run.halo.app.infra.utils.JsonUtils;

@Component
public class AuditWriter {
    public static final ZoneId ZONE = ZoneId.of("UTC");
    private static final int MAX_EVENTS = 64;
    private static final int TARGET_BYTES = 1024 * 1024;
    private final ReactiveExtensionClient client;
    private final AuditOperations operations;
    private final Clock clock;

    @Autowired
    public AuditWriter(ReactiveExtensionClient client, AuditOperations operations) {
        this(client, operations, Clock.systemUTC());
    }

    public AuditWriter(ReactiveExtensionClient client, AuditOperations operations, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.clock = clock;
    }

    public static LocalDate dayOf(Instant instant) {
        return instant.atZone(ZONE).toLocalDate();
    }

    public static String dayName(LocalDate day) {
        return "audit-" + day;
    }

    public Mono<Void> append(AuditEvent event) {
        return operations.run(() -> Mono.defer(() -> appendOnce(event, clock.instant()))
            .retryWhen(Retry.backoff(4, Duration.ofMillis(10))
                .maxBackoff(Duration.ofMillis(100))
                .filter(AuditWriter::versionConflict)
                .onRetryExhaustedThrow((spec, signal) -> signal.failure()))
            .onErrorMap(error -> error instanceof ResponseStatusException status
                && status.getStatusCode().value() == 409 ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "日审计写入失败；写入业务请检查待补审计，重要读取未返回内容", error)));
    }

    private Mono<Void> appendOnce(AuditEvent event, Instant recordedAt) {
        LocalDate date = dayOf(recordedAt);
        var matching = ListOptions.builder().andQuery(equal("spec.date", date.toString()))
            .andQuery(equal("eventIds", event.id())).build();
        return client.listAllNames(DailyAudit.class, matching, Sort.unsorted())
            .concatMap(name -> client.fetch(DailyAudit.class, name), 1)
            .concatMap(day -> Flux.fromIterable(day.getSpec().entries()))
            .filter(entry -> entry.id().equals(event.id())).next()
            .flatMap(existing -> {
                if (!existing.withRecordedAt(null).equals(event.withRecordedAt(null))) {
                    return Mono.<AuditEvent>error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "审计事件编号已对应不同内容，须核对，不能覆盖原记录"));
                }
                return Mono.just(existing);
            })
            .switchIfEmpty(Mono.defer(() -> appendToLatest(date, event.withRecordedAt(recordedAt))
                .thenReturn(event))).then();
    }

    private Mono<DailyAudit> appendToLatest(LocalDate date, AuditEvent event) {
        var options = ListOptions.builder().andQuery(equal("spec.date", date.toString())).build();
        return client.listAllNames(DailyAudit.class, options,
                Sort.by(Sort.Order.desc("metadata.name"))).next()
            .flatMap(name -> {
                // Legacy day documents remain read-only, including partially filled ones.
                if (name.equals(dayName(date))) {
                    return createShard(date, 1, event);
                }
                return client.fetch(DailyAudit.class, name).flatMap(current -> {
                    long next = Long.parseLong(name.substring(dayName(date).length() + 1)) + 1;
                    if (current.getSpec().entries().size() >= MAX_EVENTS) {
                        return createShard(date, next, event);
                    }
                    var entries = new ArrayList<>(current.getSpec().entries());
                    entries.add(event);
                    var candidate = new DailyAudit();
                    candidate.setMetadata(current.getMetadata());
                    candidate.setSpec(new DailyAudit.Spec(date, entries));
                    if (JsonUtils.objectToJson(candidate).getBytes(StandardCharsets.UTF_8).length > TARGET_BYTES) {
                        return createShard(date, next, event);
                    }
                    return client.update(candidate);
                });
            })
            .switchIfEmpty(Mono.defer(() -> createShard(date, 1, event)));
    }

    private Mono<DailyAudit> createShard(LocalDate date, long sequence, AuditEvent event) {
        if (sequence > 9_999_999_999L) {
            return Mono.error(new IllegalStateException("当日审计分片编号已耗尽"));
        }
        var shard = new DailyAudit();
        shard.setMetadata(RequestIdentity.metadata(dayName(date) + "-"
            + String.format(Locale.ROOT, "%010d", sequence)));
        // An oversized event is preserved in full and is the only entry in its shard.
        shard.setSpec(new DailyAudit.Spec(date, List.of(event)));
        return client.create(shard);
    }

    private static boolean versionConflict(Throwable error) {
        // DuplicateNameException belongs to Halo's application, not its published plugin API.
        return error instanceof OptimisticLockingFailureException
            || error.getClass().getName().equals("run.halo.app.infra.exception.DuplicateNameException");
    }

}
