package com.bi1kbu.qsl.audit;

import static run.halo.app.extension.index.query.Queries.between;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalTime;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class AuditRetentionService {
    private static final Logger LOG = LoggerFactory.getLogger(AuditRetentionService.class);
    private final ReactiveExtensionClient client;
    private final AuditOperations operations;
    private final AuditWriter audit;
    private final Clock clock;
    private ScheduledExecutorService scheduler;
    private volatile boolean started;
    private volatile Sinks.One<Void> stopped = Sinks.one();
    private volatile boolean cleaning;
    private volatile LocalDate checkedDate;

    @Autowired
    public AuditRetentionService(ReactiveExtensionClient client, AuditOperations operations, AuditWriter audit) {
        this(client, operations, audit, Clock.systemUTC());
    }

    AuditRetentionService(ReactiveExtensionClient client, AuditOperations operations, AuditWriter audit, Clock clock) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
        this.clock = clock;
    }

    public Mono<AuditRetentionModels.View> get(Actor actor) {
        return Mono.defer(() -> { requireAdmin(actor); return current().map(this::view); });
    }

    public Mono<AuditRetentionModels.Preview> preview(Actor actor, AuditRetentionModels.Policy policy) {
        return operations.run(() -> {
            requireAdmin(actor);
            Integer days = requirePolicy(policy);
            LocalDate today = today();
            LocalDate from = AuditRetentionModels.keepFrom(days, today);
            return current().flatMap(value -> expiredCount(from).map(count ->
                new AuditRetentionModels.Preview(version(value), policy, today, from, count)));
        });
    }

    public Mono<AuditRetentionModels.View> save(Actor actor, AuditRetentionModels.Edit input) {
        return operations.run(() -> {
            requireAdmin(actor);
            if (input == null || input.version() == null || input.version() < 0) {
                throw InputText.invalid("请先读取并预览保留策略");
            }
            Integer days = requirePolicy(input.policy());
            if (!today().equals(input.previewDate())) { throw conflict("UTC日期已变化，请重新预览后保存"); }
            AuditRetentionModels.keepFrom(days, today());
            return current().flatMap(value -> {
                if (input.version() != version(value)) { throw conflict("保留策略已变化，请重新读取并预览"); }
                if (value.getPendingAudit() != null) { throw conflict("请先完成保留策略的待补审计"); }
                if (cleaning) { throw conflict("清理正在运行，请完成后再修改策略"); }
                Integer before = value.getSpec().days();
                if (Objects.equals(before, days)) { return Mono.just(value); }
                var at = clock.instant();
                value.setSpec(new AuditRetention.Spec(days, actor.username(), at));
                value.setPendingAudit(new AuditEvent("audit-policy:" + UUID.randomUUID(), at,
                    actor.username(), null, "AuditRetention", AuditRetention.NAME, "UPDATE_POLICY",
                    List.of(new AuditEvent.Change("retentionDays", Objects.toString(before, null),
                        Objects.toString(days, null)))));
                return write(value.getMetadata().getVersion() == null ? client.create(value) : client.update(value));
            });
        }).flatMap(this::finishAudit).map(this::view);
    }

    public Mono<AuditRetentionModels.View> retryAudit(Actor actor) {
        return Mono.defer(() -> { requireAdmin(actor); return current(); })
            .flatMap(this::finishAudit).map(this::view);
    }

    private Mono<AuditRetention> finishAudit(AuditRetention value) {
        var event = value.getPendingAudit();
        if (event == null) { return Mono.just(value); }
        return audit.append(event).then(operations.run(() -> current().flatMap(current -> {
            if (current.getPendingAudit() == null || !event.equals(current.getPendingAudit())) {
                return Mono.just(current);
            }
            current.setPendingAudit(null);
            return write(client.update(current));
        }))).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "审计维护操作已保存，补记未完成；请刷新核对并继续补记，完成前暂停策略变更与清理", error));
    }

    public void start() {
        stopped = Sinks.one();
        started = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "qsl-audit-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try { dailyCheck().block(); }
            catch (Exception error) { LOG.error("Daily audit cleanup failed; inspect retention status", error); }
        }, 10, 60, TimeUnit.SECONDS);
    }

    public void stop() {
        started = false;
        stopped.tryEmitEmpty();
        if (scheduler != null) {
            scheduler.shutdown();
            try { scheduler.awaitTermination(10, TimeUnit.SECONDS); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
    }

    // First check after UTC 00:15; startup after that time catches up if no check ran today.
    Mono<Void> dailyCheck() {
        return Mono.defer(() -> {
            var stopSignal = stopped;
            var admitted = new AtomicBoolean();
            return operations.background(() -> {
                admitted.set(true);
                return checkRetention();
            }).takeUntilOther(stopSignal.asMono().then(Mono.defer(
                () -> admitted.get() ? Mono.never() : Mono.empty())));
        });
    }

    private Mono<Void> checkRetention() {
        return Mono.defer(() -> {
            if (!started) return Mono.empty();
            var now = clock.instant().atZone(AuditWriter.ZONE);
            if (now.toLocalTime().isBefore(LocalTime.of(0, 15)) || now.toLocalDate().equals(checkedDate)) {
                return Mono.empty();
            }
            return current().flatMap(value -> {
                if (value.getSpec().days() == null || now.toLocalDate().equals(value.getLastAutomaticCheck())) {
                    checkedDate = now.toLocalDate();
                    return Mono.empty();
                }
                if (value.getPendingAudit() != null || cleaning) { return Mono.empty(); }
                checkedDate = now.toLocalDate();
                return executeCleanup("system:qsl-audit", true, null).then();
            });
        });
    }

    public Mono<AuditRetentionModels.View> cleanup(Actor actor, AuditRetentionModels.CleanupRequest input) {
        return Mono.defer(() -> {
            requireAdmin(actor);
            if (input == null || input.version() == null || input.version() < 0) {
                throw InputText.invalid("请先读取当前保留策略");
            }
            return executeCleanup(actor.username(), false, input.version());
        });
    }

    private Mono<AuditRetentionModels.View> executeCleanup(String actor, boolean automatic, Long expectedVersion) {
        return operations.run(() -> current().flatMap(value -> {
            if (cleaning) { throw conflict("审计清理已在运行"); }
            if (expectedVersion != null && expectedVersion != version(value)) {
                throw conflict("保留策略或最近结果已变化，请刷新后重新触发");
            }
            if (value.getPendingAudit() != null) { throw conflict("请先完成维护操作的待补审计"); }
            if (value.getSpec().days() == null) { throw conflict("当前为永久保留，不清理审计分片"); }
            var run = new AuditRetention.Cleanup(UUID.randomUUID().toString(), actor, automatic,
                clock.instant(), null, AuditRetentionModels.keepFrom(value.getSpec().days(), today()),
                0, AuditRetention.Status.RUNNING, null);
            value.setLastCleanup(run);
            if (automatic) { value.setLastAutomaticCheck(today()); }
            return write(client.update(value)).doOnNext(saved -> cleaning = true).map(saved -> run);
        })).flatMap(run -> expiredNames(run.keepFrom())
            .concatMap(name -> deleteDay(name, run).then(operations.run(() -> current().flatMap(value -> {
                var previous = value.getLastCleanup();
                value.setLastCleanup(new AuditRetention.Cleanup(run.id(), actor, automatic, run.startedAt(),
                    null, run.keepFrom(), Math.incrementExact(previous.deletedDocuments()),
                    AuditRetention.Status.RUNNING, null));
                return write(client.update(value));
            }))), 1)
            .then(Mono.just(run))
            .onErrorResume(error -> finishCleanup(run, error)
                .then(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "审计清理未完成，请查看最近结果；可按当前策略重新检查", error))))
            .flatMap(completed -> finishCleanup(completed, null))
            .doFinally(signal -> cleaning = false))
            // Manual requests keep running when the browser closes, with persisted progress.
            .cache();
    }

    private Flux<String> expiredNames(LocalDate from) {
        return client.listAllNames(DailyAudit.class, expiredOptions(from), Sort.by("spec.date"));
    }

    private Mono<Void> deleteDay(String name, AuditRetention.Cleanup run) {
        return operations.run(() -> {
            if (!started) { throw conflict("清理进程已停止，请稍后重新检查"); }
            return client.fetch(DailyAudit.class, name).flatMap(day -> {
                if (!day.getSpec().date().isBefore(run.keepFrom())
                    || !day.getSpec().date().isBefore(today())) {
                    throw conflict("审计分片不在到期范围，已停止清理");
                }
                return day.getMetadata().getDeletionTimestamp() == null ? client.delete(day) : Mono.just(day);
            }).then();
        }).then(Mono.defer(() -> client.fetch(DailyAudit.class, name).hasElement()
                .flatMap(exists -> exists ? Mono.<Boolean>empty() : Mono.just(true)))
            .repeatWhenEmpty(20, repeats -> repeats.delayElements(Duration.ofMillis(100)))
            .switchIfEmpty(Mono.error(new IllegalStateException("审计分片仍待Halo回收，删除结果未核实")))
            .then());
    }

    private Mono<AuditRetentionModels.View> finishCleanup(AuditRetention.Cleanup run, Throwable error) {
        return operations.run(() -> current().flatMap(value -> {
            var previous = value.getLastCleanup();
            // A completion audit failure must not replace its durable event with another result.
            if (previous.status() != AuditRetention.Status.RUNNING) { return Mono.just(value); }
            var status = error == null ? AuditRetention.Status.COMPLETED : AuditRetention.Status.FAILED;
            String message = error == null ? null : "清理中断；计数为已核实移除的审计分片，最后一次结果可能待核对";
            var ended = clock.instant();
            value.setLastCleanup(new AuditRetention.Cleanup(run.id(), run.actor(), run.automatic(),
                run.startedAt(), ended, run.keepFrom(), previous.deletedDocuments(), status, message));
            value.setPendingAudit(new AuditEvent("audit-cleanup:" + run.id(), ended, run.actor(), null,
                "AuditRetention", AuditRetention.NAME, "CLEANUP", List.of(
                    new AuditEvent.Change("keepFrom", null, run.keepFrom().toString()),
                    new AuditEvent.Change("deletedDocuments", null, Long.toString(previous.deletedDocuments())),
                    new AuditEvent.Change("result", null, status.name()))));
            return write(client.update(value));
        })).flatMap(this::finishAudit).map(this::view);
    }

    private AuditRetention.Cleanup visibleCleanup(AuditRetention.Cleanup value) {
        if (value == null || value.status() != AuditRetention.Status.RUNNING || cleaning) { return value; }
        return new AuditRetention.Cleanup(value.id(), value.actor(), value.automatic(), value.startedAt(),
            value.finishedAt(), value.keepFrom(), value.deletedDocuments(), AuditRetention.Status.INTERRUPTED,
            "上次清理中断，保留已核实结果；可按当前策略重新检查");
    }

    private static ListOptions expiredOptions(LocalDate from) {
        return ListOptions.builder().andQuery(between("spec.date", "0000-01-01", true,
            from.toString(), false)).build();
    }

    Mono<AuditRetention> current() {
        return client.fetch(AuditRetention.class, AuditRetention.NAME).switchIfEmpty(Mono.fromSupplier(() -> {
            var value = new AuditRetention();
            value.setMetadata(RequestIdentity.metadata(AuditRetention.NAME));
            value.setSpec(new AuditRetention.Spec(null, null, null));
            return value;
        }));
    }

    private Mono<Long> expiredCount(LocalDate from) {
        if (from == null) { return Mono.just(0L); }
        return client.listAllNames(DailyAudit.class, expiredOptions(from), Sort.unsorted()).count();
    }

    private Mono<AuditRetention> write(Mono<AuditRetention> result) {
        return result.onErrorMap(error -> error instanceof OptimisticLockingFailureException
            ? conflict("保留策略已变化，请刷新核对")
            : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "保留策略保存结果待核对，请刷新读取", error));
    }

    private AuditRetentionModels.View view(AuditRetention value) {
        var s = value.getSpec();
        var today = today();
        return new AuditRetentionModels.View(version(value), AuditRetentionModels.policy(s.days()), today,
            AuditRetentionModels.keepFrom(s.days(), today), s.updatedBy(), s.updatedAt(), value.getPendingAudit() != null, visibleCleanup(value.getLastCleanup()));
    }

    static void requireAdmin(Actor actor) {
        if (!actor.superuser()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "审计保留与清理仅允许超级管理员");
        }
    }

    private static Integer requirePolicy(AuditRetentionModels.Policy policy) {
        if (policy == null) { throw InputText.invalid("保留策略不能为空"); }
        return policy.retentionDays();
    }

    private static long version(AuditRetention value) {
        return value.getMetadata().getVersion() == null ? 0 : value.getMetadata().getVersion();
    }

    private LocalDate today() { return AuditWriter.dayOf(clock.instant()); }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
