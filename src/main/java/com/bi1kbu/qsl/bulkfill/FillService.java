package com.bi1kbu.qsl.bulkfill;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.importlog.ImportBatch;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.core.extension.User;
import tools.jackson.databind.json.JsonMapper;

@Component
public class FillService {
    private static final Logger LOG = LoggerFactory.getLogger(FillService.class);
    private static final int QUERY_PAGE_SIZE = 100;
    private static final Set<String> FREQUENCY_FIELDS = Set.of("freq", "band", "freqRx", "bandRx");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String session = UUID.randomUUID().toString();
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final FillOperations operations;
    private final AuditWriter audit;
    private final AccessControl access;
    private final QsoImportMutations mutations;
    private final java.util.Set<String> jobs = ConcurrentHashMap.newKeySet();
    private ExecutorService executor;
    private volatile boolean started;

    public FillService(ReactiveExtensionClient client, CallsignService callsigns,
                       FillOperations operations, AuditWriter audit, AccessControl access,
                       QsoImportMutations mutations) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.access = access;
        this.mutations = mutations;
    }

    public void start() {
        executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "qsl-qso-fill");
            thread.setDaemon(true);
            return thread;
        });
        operations.start();
        started = true;
        // Persisted RUNNING tasks are deliberately not scheduled after a restart.
    }

    public void stop() {
        started = false;
        operations.stop();
        if (executor != null) { executor.shutdown(); }
    }

    public Mono<FillModels.Task> create(Actor actor, String callsignId, FillModels.Create input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> {
                FillTask.Scope scope = scope(input.scope());
                QsoFields patch = FillPatch.parse(input.fields());
                String evidence = InputText.required(input.evidence(), "资料依据", 2000);
                boolean frequencyConfirmed = Boolean.TRUE.equals(input.confirmFrequencyConflict());
                String id = RequestIdentity.name("qso-fill", callsignId + ":" + actor.username(),
                    input.requestId());
                String digest = RequestIdentity.digest(JSON.writeValueAsString(scope),
                    JSON.writeValueAsString(patch), evidence, Boolean.toString(frequencyConfirmed));
                return client.fetch(FillTask.class, id).flatMap(task -> {
                    if (!task.getSpec().callsignId().equals(callsignId)
                        || !task.getSpec().createdBy().equals(actor.username())
                        || !task.getSpec().requestDigest().equals(digest)) {
                        return Mono.error(conflict("请求编号已用于其他补空内容，请重新发起"));
                    }
                    return prepare(task, actor).flatMap(this::view);
                }).switchIfEmpty(Mono.defer(() -> targets(callsignId, scope).flatMap(ids -> {
                    var task = new FillTask();
                    task.setMetadata(RequestIdentity.metadata(id));
                    task.setSpec(new FillTask.Spec(callsignId, digest, scope, patch, evidence,
                        frequencyConfirmed, ids, actor.username(), Instant.now()));
                    return operations.write(client.create(task)).flatMap(saved -> prepare(saved, actor))
                        .flatMap(this::view);
                })));
            })));
    }

    public Mono<FillModels.Tasks> list(Actor actor, String callsignId, int page, int size) {
        page(page, size);
        return callsigns.requireAccessible(actor, callsignId).then(client.listBy(FillTask.class,
            ListOptions.builder().andQuery(equal("callsignId", callsignId)).build(),
            PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                Sort.Order.asc("metadata.name")))))
            .flatMap(result -> Flux.fromIterable(result.getItems()).concatMap(this::view)
                .collectList().map(items -> new FillModels.Tasks(items, page, size, result.getTotal())));
    }

    public Mono<FillModels.Task> get(Actor actor, String callsignId, String id) {
        return readable(actor, callsignId, id).flatMap(this::view);
    }

    public Mono<FillModels.Items> items(Actor actor, String callsignId, String id,
                                        int page, int size) {
        page(page, size);
        return readable(actor, callsignId, id).then(client.listBy(FillItem.class,
            ListOptions.builder().andQuery(equal("taskId", id)).build(),
            PageRequestImpl.of(page, size, Sort.by(Sort.Order.asc("number")))))
            .flatMap(result -> callsigns.requireAccessible(actor, callsignId)
                .flatMap(instance -> callsigns.permissions(actor, instance))
                .flatMap(granted -> Flux.fromIterable(result.getItems()).concatMap(item ->
                    client.fetch(Qso.class, item.getSpec().qsoId())
                        .filter(qso -> callsignId.equals(qso.getSpec().callsignId())
                            && (!qso.getDeleted() || granted.p02Manage()))
                        .map(qso -> itemView(item)).defaultIfEmpty(new FillModels.Item(item.getSpec().number(),
                            item.getSpec().qsoId(), item.getState(), List.of(), "记录已删除或无权查看其字段",
                            List.of(), null, item.getActor(), item.getAttemptedAt())))
                    .collectList().map(items -> new FillModels.Items(items, page, size, result.getTotal()))));
    }

    public Mono<FillModels.Task> confirm(Actor actor, String callsignId, String id, Long version) {
        return operations.run(() -> writable(actor, callsignId, id).flatMap(task -> {
            version(task, version);
            if (task.getState() != FillTask.State.DRAFT) {
                return Mono.error(conflict("此补空任务已确认或预览尚未完成"));
            }
            return flushAudit(task).flatMap(saved -> accountIdentity(actor).flatMap(identity -> {
                saved.setRunner(actor.username());
                saved.setRunnerIdentity(identity);
                saved.setConfirmedAt(Instant.now());
                saved.setSession(session);
                saved.setReason(null);
                saved.setState(FillTask.State.RUNNING);
                saved.setPendingAudit(event(saved, actor.username(), "CONFIRM_QSO_FILL",
                    "confirm:" + UUID.randomUUID(), List.of(new AuditEvent.Change("state", "DRAFT", "RUNNING"))));
                return operations.write(client.update(saved)).flatMap(this::flushAudit)
                    .doOnNext(this::launch).flatMap(this::view);
            }));
        }));
    }

    public Mono<FillModels.Task> resume(Actor actor, String callsignId, String id, Long version) {
        return operations.run(() -> writable(actor, callsignId, id).flatMap(task -> {
            version(task, version);
            if (jobs.contains(id)) { return Mono.error(conflict("此补空任务正在后台运行")); }
            if (task.getState() == FillTask.State.PREPARING) {
                return prepare(task, actor).flatMap(this::view);
            }
            if (task.getState() == FillTask.State.DRAFT
                || task.getState() == FillTask.State.COMPLETED) {
                return flushAudit(task).flatMap(this::view);
            }
            // A different authorized caller may trigger continuation, but may not take over
            // unstarted rows or replace the confirmed runner's durable identity.
            return confirmedRunner(task).then(flushAudit(task)).flatMap(saved -> {
                String previousState = saved.getState().name();
                saved.setSession(session);
                saved.setReason(null);
                saved.setState(FillTask.State.RUNNING);
                saved.setPendingAudit(event(saved, actor.username(), "RESUME_QSO_FILL",
                    "resume:" + UUID.randomUUID(),
                    List.of(new AuditEvent.Change("state", previousState, "RUNNING"))));
                return operations.write(client.update(saved)).flatMap(this::flushAudit)
                    .doOnNext(this::launch).flatMap(this::view);
            });
        }));
    }

    private void launch(FillTask task) {
        String id = task.getMetadata().getName();
        if (!started || !jobs.add(id)) {
            throw conflict("补空进程未就绪或任务已运行，请刷新后继续");
        }
        try {
            executor.execute(() -> {
                try { if (started) { execute(id); } }
                catch (Exception failure) {
                    LOG.error("QSO fill task {} paused", id, failure);
                    if (started && operations.available()) {
                        try { pause(id, failure).block(); }
                        catch (Exception saveFailure) {
                            LOG.error("Could not persist pause for QSO fill task {}", id, saveFailure);
                        }
                    }
                } finally { jobs.remove(id); }
            });
        } catch (RuntimeException failure) {
            jobs.remove(id);
            throw failure;
        }
    }

    private void execute(String id) {
        FillTask initial = client.get(FillTask.class, id).block();
        if (initial == null) { throw conflict("补空任务已不存在"); }
        for (String qsoId : initial.getSpec().targetIds()) {
            if (!started) { return; }
            String itemId = itemId(id, qsoId);
            operations.background(() -> client.get(FillTask.class, id)
                .switchIfEmpty(Mono.error(conflict("补空任务已不存在"))).flatMap(task ->
                access.actorFor(task.getRunner())
                    .switchIfEmpty(Mono.error(conflict("执行账号已不存在"))).flatMap(runner ->
                    client.get(FillItem.class, itemId)
                        .switchIfEmpty(Mono.error(conflict("补空逐条项已不存在")))
                        .flatMap(item -> processItem(task, runner, item))))).block();
        }
        if (!started) { return; }
        operations.background(() -> client.get(FillTask.class, id)
            .switchIfEmpty(Mono.error(conflict("补空任务已不存在"))).flatMap(task ->
            access.actorFor(task.getRunner())
                .switchIfEmpty(Mono.error(conflict("执行账号已不存在"))).flatMap(runner -> currentRunner(task, runner)
                .then(Mono.defer(() -> {
                    task.setState(FillTask.State.COMPLETED);
                    task.setReason(null);
                    task.setPendingAudit(event(task, runner.username(), "COMPLETE_QSO_FILL",
                        "complete", List.of()));
                    return operations.write(client.update(task)).flatMap(this::flushAudit);
                }))))).block();
    }

    private Mono<FillTask> pause(String id, Throwable failure) {
        return operations.background(() -> client.get(FillTask.class, id).flatMap(task -> {
            if (task.getState() == FillTask.State.COMPLETED) { return Mono.just(task); }
            String previous = task.getState().name();
            task.setState(FillTask.State.PAUSED);
            task.setReason(message(failure));
            if (task.getPendingAudit() == null) {
                task.setPendingAudit(event(task, task.getRunner(), "PAUSE_QSO_FILL",
                    "pause:" + UUID.randomUUID(),
                    List.of(new AuditEvent.Change("state", previous, "PAUSED"),
                        new AuditEvent.Change("reason", null, task.getReason()))));
            }
            return operations.write(client.update(task)).flatMap(this::flushAudit);
        }));
    }

    /** Called only by a confirmed task runner; the result is durable before the next item starts. */
    Mono<FillItem> processItem(FillTask task, Actor runner, FillItem item) {
        if (task.getState() != FillTask.State.RUNNING
            || !task.getMetadata().getName().equals(item.getSpec().taskId())
            || !task.getSpec().callsignId().equals(item.getSpec().callsignId())) {
            return Mono.error(conflict("补空任务或条目状态已变化"));
        }
        if (item.getState() != FillItem.State.READY && item.getState() != FillItem.State.FAILED) {
            return Mono.just(item);
        }
        return currentRunner(task, runner).flatMap(ignored -> beginItem(item, runner)
            .flatMap(started -> mutations.recover(runner, task.getSpec().callsignId(),
                started.getSpec().qsoId(), started.getMetadata().getName())
                .flatMap(result -> saveResult(started, result))
                .switchIfEmpty(Mono.defer(() -> client.fetch(Qso.class, started.getSpec().qsoId())
                    .filter(qso -> task.getSpec().callsignId().equals(qso.getSpec().callsignId())
                        && !qso.getDeleted())
                    .flatMap(qso -> originalActor(task, started)
                        .flatMap(actor -> processTarget(task, started, actor)))
                    .switchIfEmpty(markSkipped(started, "通联已删除或不再属于本实例"))))));
    }

    private Mono<FillItem> processTarget(FillTask task, FillItem item, Actor actor) {
        // The QSO command receipt must be checked before a fresh read: the QSO might have
        // changed after its write but before this item could persist the result.
        return mutations.fillEmpty(actor, task.getSpec().callsignId(), item.getSpec().qsoId(),
            item.getMetadata().getName(), task.getSpec().patch(), task.getSpec().evidence(),
            item.getAttemptedAt(), task.getSpec().confirmFrequencyConflict())
            .materialize().flatMap(signal -> {
                if (signal.isOnNext()) { return saveResult(item, signal.get()); }
                if (signal.isOnError()) {
                    Throwable failure = signal.getThrowable();
                    if (failure instanceof ResponseStatusException status
                        && status.getStatusCode().is4xxClientError()) {
                        return client.fetch(Qso.class, item.getSpec().qsoId())
                            .flatMap(current -> current.getDeleted()
                                || !task.getSpec().callsignId().equals(current.getSpec().callsignId())
                                    ? markSkipped(item, "通联已删除或不再属于本实例")
                                    : markFailed(item, status))
                            .switchIfEmpty(markSkipped(item, "通联已删除或不再属于本实例"));
                    }
                    return Mono.error(failure);
                }
                return Mono.error(conflict("补空动作未返回逐条结果"));
            });
    }

    private Mono<FillItem> saveResult(FillItem item, QsoImportMutations.FillResult result) {
        if (!item.getSpec().qsoId().equals(result.qsoId())) {
            return Mono.error(conflict("补空回执指向另一条通联，已停止任务"));
        }
        item.setChangedFields(result.changedFields());
        item.setState(result.changedFields().isEmpty() ? FillItem.State.NO_CHANGE
            : FillItem.State.APPLIED);
        item.setError(null);
        return operations.write(client.update(item));
    }

    private Mono<FillItem> beginItem(FillItem item, Actor runner) {
        if (item.getAttemptedAt() != null) { return Mono.just(item); }
        return accountIdentity(runner).flatMap(identity -> {
            item.setActor(runner.username());
            item.setActorIdentity(identity);
            item.setAttemptedAt(Instant.now());
            return operations.write(client.update(item));
        });
    }

    private Mono<Actor> originalActor(FillTask task, FillItem item) {
        if (item.getActor() == null || item.getActorIdentity() == null || item.getAttemptedAt() == null) {
            return Mono.error(conflict("条目操作者身份不完整，须人工核对"));
        }
        return access.actorFor(item.getActor()).flatMap(actor -> accountIdentity(actor)
            .filter(identity -> identity.equals(item.getActorIdentity()))
            .switchIfEmpty(Mono.error(conflict("原操作者账号身份已变化，须人工核对")))
            .then(callsigns.requireOperation(actor, task.getSpec().callsignId(), PermissionNode.P02))
            .thenReturn(actor));
    }

    private Mono<Actor> currentRunner(FillTask task, Actor runner) {
        if (!Objects.equals(task.getRunner(), runner.username())) {
            return Mono.error(conflict("任务执行者已变化，须刷新后继续"));
        }
        return accountIdentity(runner)
            .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.FORBIDDEN
                ? forbidden("原执行者账号不存在或已停用，须恢复原执行者账号及权限后继续") : error)
            .filter(identity -> identity.equals(task.getRunnerIdentity()))
            .switchIfEmpty(Mono.error(forbidden("原执行者账号身份已变化，不能由同名新账号继续")))
            .then(callsigns.requireOperation(runner, task.getSpec().callsignId(), PermissionNode.P02)
                .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.FORBIDDEN
                    ? forbidden("原执行者缺少本实例 P02 权限，须原执行者恢复权限后继续") : error))
            .thenReturn(runner);
    }

    private Mono<Actor> confirmedRunner(FillTask task) {
        if (task.getRunner() == null || task.getRunnerIdentity() == null) {
            return Mono.error(conflict("任务原执行者身份不完整，须人工核对"));
        }
        return access.actorFor(task.getRunner())
            .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.FORBIDDEN
                ? forbidden("原执行者账号不可用，须恢复原执行者账号及权限后继续") : error)
            .switchIfEmpty(Mono.error(forbidden("原执行者账号不存在，须恢复原执行者账号及权限后继续")))
            .flatMap(runner -> currentRunner(task, runner));
    }

    private Mono<Instant> accountIdentity(Actor actor) {
        return client.fetch(User.class, actor.username())
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getSpec() != null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(user -> user.getMetadata().getCreationTimestamp())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "执行账号不存在或已停用")));
    }

    private Mono<FillItem> markSkipped(FillItem item, String reason) {
        return Mono.defer(() -> {
            item.setState(FillItem.State.SKIPPED);
            item.setError(reason);
            return operations.write(client.update(item));
        });
    }

    private Mono<FillItem> markFailed(FillItem item, ResponseStatusException failure) {
        return Mono.defer(() -> {
            item.setState(FillItem.State.FAILED);
            item.setError(failure.getReason());
            return operations.write(client.update(item)).then(Mono.error(failure));
        });
    }

    private Mono<FillTask> prepare(FillTask task, Actor actor) {
        if (task.getState() != FillTask.State.PREPARING) { return flushAudit(task); }
        String id = task.getMetadata().getName();
        List<String> ids = task.getSpec().targetIds();
        return Flux.range(0, ids.size()).concatMap(index -> {
            String qsoId = ids.get(index);
            String itemId = itemId(id, qsoId);
            return client.fetch(FillItem.class, itemId).switchIfEmpty(Mono.defer(() ->
                client.fetch(Qso.class, qsoId).flatMap(qso -> createItem(task, qso, index + 1))
                    .switchIfEmpty(createSkippedItem(task, qsoId, index + 1))));
        }).then(Mono.defer(() -> {
            task.setState(FillTask.State.DRAFT);
            task.setPendingAudit(event(task, actor.username(), "PREVIEW_QSO_FILL", "preview",
                List.of(new AuditEvent.Change("targetCount", null, Integer.toString(ids.size())),
                    new AuditEvent.Change("evidence", null, task.getSpec().evidence()))));
            return operations.write(client.update(task)).flatMap(this::flushAudit);
        }));
    }

    private Mono<FillItem> createItem(FillTask task, Qso qso, int number) {
        String qsoId = qso.getMetadata().getName();
        if (!task.getSpec().callsignId().equals(qso.getSpec().callsignId()) || qso.getDeleted()) {
            return createSkippedItem(task, qsoId, number);
        }
        var preview = QsoFieldMerge.preview(qso.getSpec().fields(), task.getSpec().patch());
        boolean fills = preview.differences().stream().anyMatch(diff -> diff.kind() == QsoFieldMerge.DiffKind.FILL);
        boolean frequencyTouched = preview.differences().stream().anyMatch(diff ->
            diff.kind() == QsoFieldMerge.DiffKind.FILL && FREQUENCY_FIELDS.contains(diff.field()));
        String error = null;
        if (fills) {
            try {
                QsoInput.validateHistorical(QsoInput.from(preview.fields()));
                if (frequencyTouched) {
                    QsoInput.requireFrequencyConfirmation(preview.fields(),
                        task.getSpec().confirmFrequencyConflict());
                }
            } catch (ResponseStatusException failure) { error = failure.getReason(); }
        }
        FillItem.State state = !fills ? FillItem.State.NO_CHANGE
            : error == null ? FillItem.State.READY : FillItem.State.INVALID;
        return createItem(task, number, qsoId, preview.differences(), error, state);
    }

    private Mono<FillItem> createSkippedItem(FillTask task, String qsoId, int number) {
        return createItem(task, number, qsoId, List.of(), "预览期间通联已删除或不再属于本实例",
            FillItem.State.SKIPPED);
    }

    private Mono<FillItem> createItem(FillTask task, int number, String qsoId,
                                      List<QsoFieldMerge.Diff> differences, String error,
                                      FillItem.State state) {
        var item = new FillItem();
        item.setMetadata(RequestIdentity.metadata(itemId(task.getMetadata().getName(), qsoId)));
        item.setSpec(new FillItem.Spec(task.getMetadata().getName(), task.getSpec().callsignId(),
            number, qsoId, List.copyOf(differences), error));
        item.setState(state);
        return operations.write(client.create(item));
    }

    private Mono<List<String>> targets(String callsignId, FillTask.Scope scope) {
        return switch (scope.kind()) {
            case IMPORT_BATCH -> client.fetch(ImportBatch.class, scope.batchId())
                .filter(batch -> callsignId.equals(batch.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此导入批次")))
                .then(queryTargets(callsignId, "importBatchIds", scope.batchId()));
            case ACTIVITY -> client.fetch(Activity.class, scope.activityId())
                .filter(activity -> callsignId.equals(activity.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此活动")))
                .then(queryTargets(callsignId, "spec.activityId", scope.activityId()));
            case SELECTED -> Flux.fromIterable(scope.qsoIds()).concatMap(id -> client.fetch(Qso.class, id)
                .switchIfEmpty(Mono.error(notFound("所选通联不存在于本实例")))
                .flatMap(qso -> callsignId.equals(qso.getSpec().callsignId())
                    ? Mono.just(qso) : Mono.error(notFound("所选通联不存在于本实例"))))
                .filter(qso -> !qso.getDeleted()).map(qso -> qso.getMetadata().getName())
                .collectList();
        };
    }

    private Mono<List<String>> queryTargets(String callsignId, String index, String value) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
            .andQuery(equal("deleted", "false")).andQuery(equal(index, value)).build();
        Sort sort = Sort.by(Sort.Order.asc("metadata.name"));
        return client.listBy(Qso.class, options, PageRequestImpl.of(1, QUERY_PAGE_SIZE, sort))
            .flatMap(first -> {
                var ids = new ArrayList<String>();
                first.getItems().forEach(qso -> ids.add(qso.getMetadata().getName()));
                int pages = (int) ((first.getTotal() + QUERY_PAGE_SIZE - 1) / QUERY_PAGE_SIZE);
                return Flux.range(2, Math.max(0, pages - 1))
                    .concatMap(page -> client.listBy(Qso.class, options,
                        PageRequestImpl.of(page, QUERY_PAGE_SIZE, sort)))
                    .doOnNext(result -> result.getItems().forEach(qso -> ids.add(qso.getMetadata().getName())))
                    .then(Mono.fromSupplier(() -> List.copyOf(new LinkedHashSet<>(ids))));
            });
    }

    private static FillTask.Scope scope(FillTask.Scope raw) {
        if (raw == null || raw.kind() == null) { throw InputText.invalid("请选择补空范围"); }
        return switch (raw.kind()) {
            case IMPORT_BATCH -> {
                String id = InputText.required(raw.batchId(), "导入批次ID", 100);
                if (raw.activityId() != null || raw.qsoIds() != null) {
                    throw InputText.invalid("导入批次范围不能混用其他选择");
                }
                yield new FillTask.Scope(raw.kind(), id, null, null);
            }
            case ACTIVITY -> {
                String id = InputText.required(raw.activityId(), "活动ID", 100);
                if (raw.batchId() != null || raw.qsoIds() != null) {
                    throw InputText.invalid("活动范围不能混用其他选择");
                }
                yield new FillTask.Scope(raw.kind(), null, id, null);
            }
            case SELECTED -> {
                if (raw.batchId() != null || raw.activityId() != null
                    || raw.qsoIds() == null || raw.qsoIds().isEmpty()) {
                    throw InputText.invalid("请勾选通联且只使用一种补空范围");
                }
                var ids = new LinkedHashSet<String>();
                for (String id : raw.qsoIds()) { ids.add(InputText.required(id, "通联ID", 100)); }
                yield new FillTask.Scope(raw.kind(), null, null, List.copyOf(ids));
            }
        };
    }

    private Mono<FillTask> readable(Actor actor, String callsignId, String id) {
        return callsigns.requireAccessible(actor, callsignId).then(client.fetch(FillTask.class, id)
            .filter(task -> callsignId.equals(task.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(notFound("本实例中不存在此补空任务"))));
    }

    private Mono<FillTask> writable(Actor actor, String callsignId, String id) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(client.fetch(FillTask.class, id)
                .filter(task -> callsignId.equals(task.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此补空任务"))));
    }

    private Mono<FillTask> flushAudit(FillTask task) {
        if (task.getPendingAudit() == null) { return Mono.just(task); }
        return audit.append(task.getPendingAudit()).then(Mono.defer(() -> {
            task.setPendingAudit(null);
            return operations.write(client.update(task));
        }));
    }

    private Mono<FillModels.Task> view(FillTask task) {
        var counts = new LinkedHashMap<String, Long>();
        return Flux.fromArray(FillItem.State.values()).concatMap(state -> client.listBy(FillItem.class,
            ListOptions.builder().andQuery(equal("taskId", task.getMetadata().getName()))
                .andQuery(equal("state", state.name())).build(), PageRequestImpl.of(1, 1))
            .doOnNext(result -> counts.put(state.name(), result.getTotal())))
            .then(Mono.fromSupplier(() -> {
                FillTask.State state = task.getState();
                String reason = task.getReason();
                if (state == FillTask.State.RUNNING
                    && (!session.equals(task.getSession()) || !jobs.contains(task.getMetadata().getName()))) {
                    state = FillTask.State.PAUSED;
                    reason = "进程中断，请检查已保存逐条结果并手动继续";
                }
                return new FillModels.Task(task.getMetadata().getName(), task.getMetadata().getVersion(),
                    state, reason, task.getSpec().scope(), task.getSpec().patch(), task.getSpec().evidence(),
                    task.getSpec().confirmFrequencyConflict(), task.getSpec().targetIds().size(),
                    task.getSpec().createdBy(), task.getSpec().createdAt(), task.getRunner(),
                    task.getConfirmedAt(), task.getPendingAudit() != null, counts);
            }));
    }

    private static FillModels.Item itemView(FillItem item) {
        return new FillModels.Item(item.getSpec().number(), item.getSpec().qsoId(), item.getState(),
            item.getSpec().preview(), item.getSpec().previewError(), item.getChangedFields(),
            item.getError(), item.getActor(), item.getAttemptedAt());
    }

    private static String itemId(String taskId, String qsoId) {
        return "qso-fill-item-" + UUID.nameUUIDFromBytes((taskId + ":" + qsoId)
            .getBytes(StandardCharsets.UTF_8));
    }

    private static AuditEvent event(FillTask task, String actor, String action, String suffix,
                                    List<AuditEvent.Change> changes) {
        String id = task.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, Instant.now(), actor, task.getSpec().callsignId(),
            "QsoFillTask", id, action, changes);
    }

    private static void page(int page, int size) {
        if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("分页须从1开始，每页1至100条"); }
    }
    private static void version(FillTask task, Long version) {
        if (version == null || !version.equals(task.getMetadata().getVersion())) {
            throw conflict("补空任务已变化，请刷新后操作");
        }
    }
    private static String message(Throwable failure) {
        return failure instanceof ResponseStatusException status ? status.getReason()
            : "处理失败，任务已暂停；请核对服务器日志后继续";
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    private static ResponseStatusException forbidden(String message) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, message);
    }
    private static ResponseStatusException notFound(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }
}
