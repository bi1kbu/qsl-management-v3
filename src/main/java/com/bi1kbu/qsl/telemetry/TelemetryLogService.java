package com.bi1kbu.qsl.telemetry;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class TelemetryLogService {
    public static final int MAX_ATTEMPTS = 4;
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final TelemetryOperations operations;
    public TelemetryLogService(ReactiveExtensionClient client, AccessControl access, TelemetryOperations operations) {
        this.client = client; this.access = access; this.operations = operations;
    }
    public record View(String reportId, String siteId, String receiverUrl, String siteUrl,
                       TelemetryModels.Report report, TelemetryReportLog.Trigger trigger, Instant createdAt,
                       TelemetryModels.Outcome outcome, Instant finishedAt, String message,
                       int attemptCount, Instant lastAttemptAt, Instant nextRetryAt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String requestBody) { }
    public record Page(List<View> items, int page, int size, long total, boolean hasNext, boolean hasPrevious) { }

    public Mono<Page> list(Actor actor, int page, int size) {
        return operations.run(() -> access.requireSuperuser(actor).then(Mono.defer(() -> {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于零，每页数量须为1至100"); }
            return client.listBy(TelemetryReportLog.class, ListOptions.builder().build(),
                PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("spec.createdAt"), Sort.Order.asc("metadata.name"))))
                .map(result -> new Page(result.getItems().stream().map(log -> view(log, false)).toList(),
                    page, size, result.getTotal(), (long) page * size < result.getTotal(), page > 1));
        })));
    }

    public Mono<View> get(Actor actor, String id) {
        return operations.run(() -> access.requireSuperuser(actor).then(Mono.defer(() -> {
            try {
                if (!UUID.fromString(id).toString().equals(id)) { throw new IllegalArgumentException(); }
            } catch (IllegalArgumentException error) { throw InputText.invalid("上报记录编号无效"); }
            return required(id).map(log -> view(log, true));
        })));
    }

    /** Caller holds TelemetryOperations; a report has one history row throughout all attempts. */
    Mono<TelemetryReportLog> create(TelemetrySettings value, TelemetryReportLog.Trigger trigger, Instant now) {
        return create(value.getSpec(), value.getPendingReport(), trigger, now);
    }

    Mono<TelemetryReportLog> create(TelemetrySettings.Spec spec, TelemetryModels.Report report,
                                    TelemetryReportLog.Trigger trigger, Instant now) {
        String id = report.reportId();
        return client.fetch(TelemetryReportLog.class, id).flatMap(existing -> {
            if (!existing.getSpec().report().equals(report)
                || !existing.getSpec().siteId().equals(spec.siteId())) {
                return Mono.error(conflict("报告编号已经对应其他内容"));
            }
            return Mono.just(existing);
        }).switchIfEmpty(Mono.defer(() -> {
            var log = new TelemetryReportLog();
            log.setMetadata(RequestIdentity.metadata(id));
            log.setSpec(new TelemetryReportLog.Spec(spec.siteId(), spec.receiverUrl(),
                spec.siteUrl(), report, trigger, now));
            log.setMessage("报告已保存，等待首次发送");
            return operations.checkGeneration().then(Mono.defer(() -> client.create(log)));
        }));
    }

    Mono<TelemetryReportLog> nextQueued() {
        return client.listBy(TelemetryReportLog.class, queued(), PageRequestImpl.of(1, 1,
            Sort.by(Sort.Order.asc("spec.createdAt"), Sort.Order.asc("metadata.name"))))
            .flatMap(result -> result.getItems().isEmpty() ? Mono.empty() : Mono.just(result.getItems().getFirst()));
    }

    Mono<Void> cancelQueued(String reason, Instant now) {
        return client.listAll(TelemetryReportLog.class, queued(), Sort.by("metadata.name"))
            .concatMap(log -> cancel(log.getMetadata().getName(), reason, now), 1).then();
    }

    private static ListOptions queued() {
        return ListOptions.builder().andQuery(equal("attemptCount", "0"))
            .andQuery(equal("outcome", "UNKNOWN")).build();
    }

    /** Persist admission and a crash-recovery deadline before networking; a restart cannot reset the budget. */
    Mono<TelemetryReportLog> begin(String id, Instant now) {
        return required(id).flatMap(log -> {
            if (terminal(log) || log.getAttemptCount() >= MAX_ATTEMPTS) {
                return Mono.error(conflict("本报告已结束，不能再次发送"));
            }
            if (log.getAttemptCount() > 0 && (log.getNextRetryAt() == null || now.isBefore(log.getNextRetryAt()))) {
                return Mono.error(conflict("本报告尚未到自动重试时间"));
            }
            int attempt = log.getAttemptCount() + 1;
            log.setAttemptCount(attempt); log.setLastAttemptAt(now);
            log.setNextRetryAt(attempt < MAX_ATTEMPTS ? now.plusSeconds(delaySeconds(attempt)) : null);
            log.setOutcome(TelemetryModels.Outcome.UNKNOWN); log.setFinishedAt(null);
            log.setMessage("正在发送第" + attempt + "次，接收结果尚未确认");
            return write(log);
        });
    }

    Mono<TelemetryReportLog> complete(String id, int attempt, boolean succeeded, String message, Instant now) {
        return required(id).flatMap(log -> {
            if (log.getAttemptCount() != attempt || log.getOutcome() == TelemetryModels.Outcome.SUCCEEDED
                || !succeeded && log.getOutcome() == TelemetryModels.Outcome.CANCELLED) { return Mono.just(log); }
            log.setOutcome(succeeded ? TelemetryModels.Outcome.SUCCEEDED : TelemetryModels.Outcome.FAILED);
            log.setMessage(message);
            boolean finished = succeeded || attempt >= MAX_ATTEMPTS;
            log.setNextRetryAt(finished ? null : now.plusSeconds(delaySeconds(attempt)));
            log.setFinishedAt(finished ? now : null);
            return write(log);
        });
    }

    Mono<TelemetryReportLog> cancel(String id, String reason, Instant now) {
        return client.fetch(TelemetryReportLog.class, id).flatMap(log -> {
            if (terminal(log)) { return Mono.just(log); }
            log.setOutcome(TelemetryModels.Outcome.CANCELLED); log.setMessage(reason);
            log.setNextRetryAt(null); log.setFinishedAt(now);
            return write(log);
        });
    }

    /** A fourth in-flight attempt interrupted by a crash has no remaining retry budget. */
    Mono<TelemetryReportLog> exhaustedAfterInterruption(TelemetryReportLog log, Instant now) {
        if (log.getAttemptCount() != MAX_ATTEMPTS || log.getOutcome() != TelemetryModels.Outcome.UNKNOWN) { return Mono.just(log); }
        log.setOutcome(TelemetryModels.Outcome.FAILED); log.setNextRetryAt(null); log.setFinishedAt(now);
        log.setMessage("发送失败，接收结果未确认；首次发送及三次重试已用尽");
        return write(log);
    }

    Mono<TelemetryReportLog> required(String id) {
        return client.fetch(TelemetryReportLog.class, id).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "上报记录不存在")));
    }
    private Mono<TelemetryReportLog> write(TelemetryReportLog log) {
        return operations.checkGeneration().then(Mono.defer(() -> client.update(log)));
    }
    static long delaySeconds(int completedAttempt) {
        return switch (completedAttempt) { case 1 -> 60; case 2 -> 180; case 3 -> 600;
            default -> throw new IllegalArgumentException("已无自动重试额度"); };
    }
    static boolean terminal(TelemetryReportLog log) {
        return log.getOutcome() == TelemetryModels.Outcome.SUCCEEDED || log.getOutcome() == TelemetryModels.Outcome.CANCELLED
            || log.getOutcome() == TelemetryModels.Outcome.FAILED && log.getAttemptCount() >= MAX_ATTEMPTS;
    }
    private static View view(TelemetryReportLog log, boolean detail) {
        var spec = log.getSpec();
        return new View(spec.report().reportId(), spec.siteId(), spec.receiverUrl(), spec.siteUrl(), spec.report(),
            spec.trigger(), spec.createdAt(), log.getOutcome(), log.getFinishedAt(), log.getMessage(),
            log.getAttemptCount(), log.getLastAttemptAt(), log.getNextRetryAt(),
            detail ? TelemetryReportBody.encode(spec.report()) : null);
    }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
}
