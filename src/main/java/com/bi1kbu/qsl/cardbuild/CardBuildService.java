package com.bi1kbu.qsl.cardbuild;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.backup.BackupVersions;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardCreationConflict;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class CardBuildService {
    private static final Logger LOG = LoggerFactory.getLogger(CardBuildService.class);
    private static final String INTERRUPTED = "进程中断，请检查已保存逐卡结果并手动继续";
    private final String session = UUID.randomUUID().toString();
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardBuildOperations operations;
    private final AuditWriter audit;
    private final AccessControl access;
    private final QsoSelection selection;
    private final StockService stock;
    private final CardService cards;
    private final CardImageService images;
    private final Set<String> jobs = ConcurrentHashMap.newKeySet();
    private ExecutorService executor;
    private volatile boolean started;

    public CardBuildService(ReactiveExtensionClient client, CallsignService callsigns,
                            CardBuildOperations operations, AuditWriter audit, AccessControl access,
                            QsoSelection selection, StockService stock, CardService cards,
                            CardImageService images) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.audit = audit;
        this.access = access;
        this.selection = selection;
        this.stock = stock;
        this.cards = cards;
        this.images = images;
    }

    public void start() {
        executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "qsl-card-build");
            thread.setDaemon(true);
            return thread;
        });
        operations.start();
        started = true;
    }

    public void stop() {
        started = false;
        operations.stop();
        if (executor != null) { executor.shutdown(); }
    }

    public Mono<CardBuildModels.Task> create(Actor actor, String callsignId, CardBuildModels.Create input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> {
                var scope = requireScope(input);
                String batchId = InputText.required(input.batchId(), "卡片批次", 128);
                String id = RequestIdentity.name("card-build", callsignId + ":" + actor.username(),
                    input.requestId());
                String digest = RequestIdentity.digest(batchId, scope.name(),
                    Objects.toString(input.qsoIds(), null), Objects.toString(input.filters(), null));
                return client.fetch(CardBuildTask.class, id).flatMap(existing -> {
                    if (!callsignId.equals(existing.getSpec().callsignId())
                        || !actor.username().equals(existing.getSpec().createdBy())
                        || !digest.equals(existing.getSpec().requestDigest())) {
                        return Mono.error(conflict("请求编号已用于其他批量建卡内容"));
                    }
                    return flushAudit(existing).flatMap(task ->
                        readAudit(task, actor, "READ_CARD_BUILD_PREVIEW")
                            .then(view(actor, task)));
                }).switchIfEmpty(Mono.defer(() -> accountIdentity(actor)
                    .flatMap(identity -> stockSnapshot(actor, callsignId, batchId)
                    .doOnNext(CardBuildService::requireStockUsable)
                    .flatMap(current -> selection.selectForCardBuild(actor, callsignId,
                            scope == CardBuildTask.Scope.SELECTED ? input.qsoIds() : null,
                            filters(input.filters()))
                        .flatMap(qsos -> plan(callsignId, qsos, current.design().qsoCapacity())
                            .flatMap(plan -> {
                                var task = new CardBuildTask();
                                Instant now = Instant.now();
                                task.setMetadata(RequestIdentity.metadata(id));
                                task.setSpec(new CardBuildTask.Spec(callsignId, batchId, scope,
                                    input.filters(), digest, plan, freeze(current), actor.username(), now,
                                    identity));
                                task.setAdoptedStock(freeze(current));
                                task.setPendingAudit(event(task, actor.username(), "PREVIEW_CARD_BUILD",
                                    "preview", List.of(new AuditEvent.Change("plannedCards", null,
                                        Integer.toString((int) plan.stream()
                                            .filter(item -> item.exclusionReason() == null).count())))));
                                return operations.write(client.create(task)).flatMap(this::flushAudit)
                                    .flatMap(saved -> view(actor, saved));
                            }))))));
            })));
    }

    public Mono<CardBuildModels.Tasks> list(Actor actor, String callsignId, int page, int size) {
        page(page, size);
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .then(client.listBy(CardBuildTask.class, ListOptions.builder()
                    .andQuery(equal("spec.callsignId", callsignId)).build(),
                PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                    Sort.Order.asc("metadata.name")))))
            .flatMap(result -> Flux.fromIterable(result.getItems())
                .concatMap(task -> view(actor, task)).collectList()
                .map(items -> new CardBuildModels.Tasks(items, page, size, result.getTotal()))));
    }

    public Mono<CardBuildModels.Task> get(Actor actor, String callsignId, String id) {
        return operations.run(() -> readable(actor, callsignId, id)
            .flatMap(task -> readAudit(task, actor, "READ_CARD_BUILD")
                .then(view(actor, task))));
    }

    public Mono<CardBuildModels.Items> items(Actor actor, String callsignId, String id,
                                             int page, int size) {
        page(page, size);
        return operations.run(() -> readable(actor, callsignId, id).flatMap(task ->
            readAudit(task, actor, "READ_CARD_BUILD_ITEMS").then(Mono.defer(() -> {
                var plan = task.getSpec().plan();
                int from = (int) Math.min((long) (page - 1) * size, plan.size());
                int to = Math.min(from + size, plan.size());
                return Flux.fromIterable(plan.subList(from, to))
                    .concatMap(item -> itemView(actor, task, item)).collectList()
                    .map(items -> new CardBuildModels.Items(items, page, size, plan.size()));
            }))));
    }

    public Mono<CardBuildModels.Task> confirm(Actor actor, String callsignId, String id,
                                               CardBuildModels.Continue input) {
        return operations.run(() -> writable(actor, callsignId, id).flatMap(task -> {
            version(task, input == null ? null : input.version());
            if (task.getState() != CardBuildTask.State.DRAFT) {
                return Mono.error(conflict("此批量建卡任务已确认"));
            }
            return originalRunner(task).flatMap(runner -> stockSnapshot(runner, callsignId,
                task.getSpec().batchId())
                .flatMap(current -> {
                    checkStockVersions(input, current, false);
                    return flushAudit(task).flatMap(saved -> {
                    saved.setRunner(runner.username());
                    saved.setRunnerIdentity(saved.getSpec().createdIdentity());
                    saved.setConfirmedAt(Instant.now());
                    saved.setSession(session);
                    boolean changed = stockChanged(saved.getSpec().stock(), current)
                        || BackupVersions.stockChanged(saved);
                    String issue = stockIssue(current);
                    boolean paused = changed || issue != null;
                    saved.setState(paused ? CardBuildTask.State.PAUSED : CardBuildTask.State.RUNNING);
                    saved.setReason(issue != null ? issue : changed
                        ? "卡款或批次已变化，请核对当前图片、容量和库存后继续" : null);
                    saved.setPendingAudit(event(saved, actor.username(), "CONFIRM_CARD_BUILD",
                        "confirm:" + input.version(), List.of(new AuditEvent.Change("state", "DRAFT",
                            saved.getState().name()))));
                    return operations.write(client.update(saved)).flatMap(this::flushAudit)
                        .doOnNext(next -> { if (!paused) { launch(next); } })
                        .flatMap(next -> view(actor, next));
                    });
                }));
        }));
    }

    public Mono<CardBuildModels.Task> resume(Actor actor, String callsignId, String id,
                                              CardBuildModels.Continue input) {
        return operations.run(() -> writable(actor, callsignId, id).flatMap(task -> {
            version(task, input == null ? null : input.version());
            if (jobs.contains(id)) { return Mono.error(conflict("任务正在后台运行")); }
            if (task.getState() == CardBuildTask.State.DRAFT) {
                return Mono.error(conflict("任务尚未确认"));
            }
            if (task.getState() == CardBuildTask.State.COMPLETED) {
                return flushAudit(task).flatMap(saved -> view(actor, saved));
            }
            return confirmedRunner(task).flatMap(runner -> largestRemaining(task).flatMap(largest -> {
                // A card may have been saved before its receipt. Replay that exact command first,
                // even if the source stock is no longer readable or usable for new cards.
                if (largest == 0) { return resumeWithStock(actor, task, task.getAdoptedStock(), input); }
                return stockSnapshot(runner, callsignId, task.getSpec().batchId()).flatMap(current -> {
                    checkStockVersions(input, current, true);
                    requireStockUsable(current);
                    if (largest > current.design().qsoCapacity()) {
                        return Mono.error(conflict("当前卡款容量小于未建卡的原计划分组，须重新预览"));
                    }
                    return resumeWithStock(actor, task, freeze(current), input);
                });
            }));
        }));
    }

    private Mono<CardBuildModels.Task> resumeWithStock(Actor actor, CardBuildTask task,
                                                       CardBuildTask.StockSnapshot adopted,
                                                       CardBuildModels.Continue input) {
        return flushAudit(task).flatMap(saved -> {
            saved.setAdoptedStock(adopted);
            BackupVersions.stockConfirmed(saved);
            saved.setSession(session);
            saved.setState(CardBuildTask.State.RUNNING);
            saved.setReason(null);
            saved.setPendingAudit(event(saved, actor.username(), "RESUME_CARD_BUILD",
                "resume:" + input.version(), List.of(new AuditEvent.Change("state",
                    task.getState().name(), "RUNNING"))));
            return operations.write(client.update(saved)).flatMap(this::flushAudit)
                .doOnNext(this::launch).flatMap(next -> view(actor, next));
        });
    }

    private void launch(CardBuildTask task) {
        String id = task.getMetadata().getName();
        if (!started || !jobs.add(id)) { throw conflict("建卡进程未就绪或任务正在运行"); }
        try {
            executor.execute(() -> {
                try { if (started) { execute(id); } }
                catch (Exception failure) {
                    LOG.error("Card build task {} paused", id, failure);
                    if (started && operations.available()) {
                        try { pause(id, failure).block(); }
                        catch (Exception saveFailure) {
                            LOG.error("Could not persist pause for card build task {}", id, saveFailure);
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
        CardBuildTask initial = client.get(CardBuildTask.class, id).block();
        if (initial == null) { throw conflict("建卡任务已不存在"); }
        for (var planned : initial.getSpec().plan()) {
            if (!started) { return; }
            if (planned.exclusionReason() != null) { continue; }
            operations.background(() -> client.get(CardBuildTask.class, id)
                .switchIfEmpty(Mono.error(conflict("建卡任务已不存在")))
                .flatMap(task -> confirmedRunner(task)
                    .flatMap(runner -> processItem(task, planned, runner)))).block();
        }
        if (!started) { return; }
        operations.background(() -> client.get(CardBuildTask.class, id)
            .switchIfEmpty(Mono.error(conflict("建卡任务已不存在")))
            .flatMap(task -> confirmedRunner(task).flatMap(runner -> {
                task.setState(CardBuildTask.State.COMPLETED);
                task.setReason(null);
                task.setPendingAudit(event(task, runner.username(), "COMPLETE_CARD_BUILD", "complete", List.of()));
                return operations.write(client.update(task)).flatMap(this::flushAudit);
            }))).block();
    }

    private Mono<CardBuildItem> processItem(CardBuildTask task, CardBuildTask.PlanCard planned,
                                             Actor runner) {
        if (task.getState() != CardBuildTask.State.RUNNING) {
            return Mono.error(conflict("建卡任务状态已变化"));
        }
        String id = itemId(task.getMetadata().getName(), planned.number());
        return client.fetch(CardBuildItem.class, id)
            .doOnNext(item -> {
                if (!task.getMetadata().getName().equals(item.getSpec().taskId())
                    || planned.number() != item.getSpec().number() || item.getState() == null) {
                    throw conflict("逐卡回执与计划不一致，已停止任务");
                }
            })
            .switchIfEmpty(Mono.defer(() -> {
                if (!BackupVersions.qsoChanged(task, planned)) {
                    return createPlannedCard(task, planned, runner);
                }
                // A saved card still wins over an outdated plan when only its result receipt was lost.
                String cardId = RequestIdentity.name("card", task.getSpec().callsignId() + ":" + runner.username(),
                    requestId(task.getMetadata().getName(), planned.number()));
                return client.fetch(Card.class, cardId).hasElement().flatMap(created -> created
                    ? createPlannedCard(task, planned, runner)
                    : saveResult(task, planned, CardBuildItem.State.SKIPPED, null,
                        "恢复前通联已变化或不存在，跳过原计划卡片"));
            }));
    }

    private Mono<CardBuildItem> createPlannedCard(CardBuildTask task, CardBuildTask.PlanCard planned,
                                                   Actor runner) {
        var versions = new LinkedHashMap<String, Long>();
        for (var qso : planned.qsos()) { versions.put(qso.qsoId(), qso.version()); }
        var adopted = task.getAdoptedStock();
        var command = new CardModels.CreateCard(requestId(task.getMetadata().getName(), planned.number()),
            task.getSpec().batchId(), planned.qsos().stream()
                .map(CardBuildTask.QsoHint::qsoId).toList(), versions,
            adopted.design().version(), adopted.batch().version());
        return cards.create(runner, task.getSpec().callsignId(), command)
            .flatMap(card -> saveResult(task, planned, CardBuildItem.State.CREATED, card.cardId(), null))
            .onErrorResume(CardCreationConflict.class, error ->
                error.reasonCode() == CardCreationConflict.Reason.QSO_CHANGED
                    || error.reasonCode() == CardCreationConflict.Reason.QSO_UNAVAILABLE
                    ? saveResult(task, planned, CardBuildItem.State.SKIPPED, null, error.getReason())
                    : Mono.error(error));
    }

    private Mono<CardBuildItem> saveResult(CardBuildTask task, CardBuildTask.PlanCard planned,
                                            CardBuildItem.State state, String cardId, String reason) {
        var item = new CardBuildItem();
        item.setMetadata(RequestIdentity.metadata(itemId(task.getMetadata().getName(), planned.number())));
        item.setSpec(new CardBuildItem.Spec(task.getMetadata().getName(), planned.number()));
        item.setState(state);
        item.setCardId(cardId);
        item.setReason(reason);
        return operations.write(client.create(item));
    }

    private Mono<CardBuildTask> pause(String id, Throwable failure) {
        return operations.background(() -> client.get(CardBuildTask.class, id).flatMap(task -> {
            if (task.getState() == CardBuildTask.State.COMPLETED) { return Mono.just(task); }
            String previous = task.getState().name();
            task.setState(CardBuildTask.State.PAUSED);
            task.setReason(message(failure));
            if (task.getPendingAudit() == null) {
                task.setPendingAudit(event(task, task.getRunner(), "PAUSE_CARD_BUILD",
                    "pause:" + task.getMetadata().getVersion(), List.of(new AuditEvent.Change("state",
                        previous, "PAUSED"))));
            }
            return operations.write(client.update(task)).flatMap(this::flushAudit);
        }));
    }

    private Mono<Long> largestRemaining(CardBuildTask task) {
        return Flux.fromIterable(task.getSpec().plan())
            .filter(plan -> plan.exclusionReason() == null)
            .concatMap(plan -> client.fetch(CardBuildItem.class,
                    itemId(task.getMetadata().getName(), plan.number()))
                .map(item -> 0L).switchIfEmpty(Mono.defer(() -> {
                    String cardId = RequestIdentity.name("card",
                        task.getSpec().callsignId() + ":" + task.getRunner(),
                        requestId(task.getMetadata().getName(), plan.number()));
                    return client.fetch(Card.class, cardId).map(card -> {
                        if (!task.getSpec().callsignId().equals(card.getSpec().callsignId())
                            || !task.getRunner().equals(card.getSpec().createdBy())
                            || !task.getSpec().batchId().equals(card.getSpec().batchId())
                            || !card.getSpec().qsoSnapshots().stream()
                                .map(Card.QsoSnapshot::qsoId).toList()
                                .equals(plan.qsos().stream().map(CardBuildTask.QsoHint::qsoId).toList())) {
                            throw conflict("已建卡回执与原计划不一致，须人工核对");
                        }
                        return 0L;
                    }).defaultIfEmpty((long) plan.qsos().size());
                })))
            .reduce(0L, Math::max);
    }

    private Mono<List<CardBuildTask.PlanCard>> plan(String callsignId, List<Qso> qsos, long capacity) {
        return Flux.fromIterable(qsos).concatMap(qso -> preview(callsignId, qso)).collectList()
            .map(previews -> CardBuildPlanning.group(previews, capacity));
    }

    private Mono<CardBuildPlanning.Candidate> preview(String callsignId, Qso qso) {
        var fields = qso.getSpec().fields();
        var hint = new CardBuildTask.QsoHint(qso.getMetadata().getName(), qso.getMetadata().getVersion(),
            fields.stationCallsign(), fields.call(), fields.qsoDate() == null ? null : fields.qsoDate().toString(),
            fields.timeOn(), fields.mode(), fields.band(),
            fields.freq() == null ? null : fields.freq().toPlainString());
        if (!callsignId.equals(qso.getSpec().callsignId())) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "所选 QSO 不属于当前实例"));
        }
        if (qso.getDeleted()) { return Mono.just(new CardBuildPlanning.Candidate(hint, "通联已软删除")); }
        if (qso.getPendingAudit() != null || qso.getPendingReference() != null) {
            return Mono.just(new CardBuildPlanning.Candidate(hint, "通联有待完成操作"));
        }
        if (hint.version() == null) {
            return Mono.just(new CardBuildPlanning.Candidate(hint, "通联版本未知"));
        }
        if (key(fields.stationCallsign()) == null || key(fields.call()) == null) {
            return Mono.just(new CardBuildPlanning.Candidate(hint, "双方实际完整呼号有缺项"));
        }
        return client.countBy(Card.class, ListOptions.builder()
                .andQuery(equal("spec.currentQsoIds", hint.qsoId())).build())
            .switchIfEmpty(Mono.error(new IllegalStateException("QSO 关联计数未返回结果")))
            .map(count -> new CardBuildPlanning.Candidate(hint,
                count > 0 ? "通联已关联未释放卡片" : null));
    }

    private Mono<CardBuildModels.Stock> stockSnapshot(Actor actor, String callsignId, String batchId) {
        return stock.getBatch(actor, callsignId, batchId).flatMap(batch ->
            stock.getDesign(actor, callsignId, batch.cardDesignId())
                .map(design -> new CardBuildModels.Stock(CardBuildModels.Design.from(design),
                    CardBuildModels.Batch.from(batch))));
    }

    private Mono<CardBuildModels.Task> view(Actor actor, CardBuildTask task) {
        return Mono.zip(
            client.countBy(CardBuildItem.class, ListOptions.builder()
                .andQuery(equal("taskId", task.getMetadata().getName()))
                .andQuery(equal("state", "CREATED")).build()),
            client.countBy(CardBuildItem.class, ListOptions.builder()
                .andQuery(equal("taskId", task.getMetadata().getName()))
                .andQuery(equal("state", "SKIPPED")).build()))
            .flatMap(counts -> stockSnapshot(actor, task.getSpec().callsignId(), task.getSpec().batchId())
                .map(current -> new CurrentStock(current, (stockChanged(task.getAdoptedStock(), current)
                    || BackupVersions.stockChanged(task))
                    ? "卡款或批次已变化，请核对当前图片、容量和库存" : null))
                .onErrorResume(error -> Mono.just(new CurrentStock(null, message(error))))
                .flatMap(current -> thaw(task.getSpec().stock()).map(original -> {
                    long excluded = task.getSpec().plan().stream()
                        .filter(plan -> plan.exclusionReason() != null).count();
                    long created = counts.getT1();
                    long skipped = counts.getT2() + excluded;
                    var values = Map.of("READY", (long) task.getSpec().plan().size() - created - skipped,
                        "CREATED", created, "SKIPPED", skipped);
                    var state = task.getState();
                    String reason = task.getReason();
                    if (state == CardBuildTask.State.RUNNING
                        && (!session.equals(task.getSession()) || !jobs.contains(task.getMetadata().getName()))) {
                        state = CardBuildTask.State.PAUSED;
                        reason = INTERRUPTED;
                    }
                    int qsos = task.getSpec().plan().stream()
                        .mapToInt(plan -> plan.qsos().size()).sum();
                    int cards = (int) task.getSpec().plan().stream()
                        .filter(plan -> plan.exclusionReason() == null).count();
                    return new CardBuildModels.Task(task.getMetadata().getName(), task.getMetadata().getVersion(),
                        state, reason, task.getSpec().scope(), task.getSpec().batchId(), qsos, cards,
                        task.getSpec().createdBy(), task.getSpec().createdAt(), task.getRunner(),
                        task.getConfirmedAt(), task.getPendingAudit() != null, values, original,
                        current.value(), current.issue());
                })));
    }

    private Mono<CardBuildModels.Item> itemView(Actor actor, CardBuildTask task, CardBuildTask.PlanCard plan) {
        return readableHints(actor, task, plan).flatMap(hints ->
            client.fetch(CardBuildItem.class, itemId(task.getMetadata().getName(), plan.number()))
                .map(item -> new CardBuildModels.Item(plan.number(),
                    item.getState() == CardBuildItem.State.CREATED ? CardBuildModels.ItemState.CREATED
                        : CardBuildModels.ItemState.SKIPPED,
                    hints, item.getCardId(), item.getReason()))
                .defaultIfEmpty(new CardBuildModels.Item(plan.number(),
                    plan.exclusionReason() == null ? CardBuildModels.ItemState.READY
                        : CardBuildModels.ItemState.SKIPPED,
                    hints, null, plan.exclusionReason())));
    }

    private Mono<List<CardBuildTask.QsoHint>> readableHints(Actor actor, CardBuildTask task,
                                                             CardBuildTask.PlanCard plan) {
        return callsigns.requireAccessible(actor, task.getSpec().callsignId())
            .flatMap(instance -> callsigns.permissions(actor, instance))
            .flatMap(granted -> Flux.fromIterable(plan.qsos())
                .concatMap(hint -> client.fetch(Qso.class, hint.qsoId())
                    .filter(qso -> task.getSpec().callsignId().equals(qso.getSpec().callsignId())
                        && (!qso.getDeleted() || granted.p02Manage()))
                    .map(ignored -> hint).defaultIfEmpty(new CardBuildTask.QsoHint(hint.qsoId(),
                        null, null, null, null, null, null, null, null)))
                .collectList());
    }

    private Mono<CardBuildTask> readable(Actor actor, String callsignId, String id) {
        return callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P03)
            .then(client.fetch(CardBuildTask.class, id)
                .filter(task -> callsignId.equals(task.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(notFound("本实例中不存在此建卡任务"))));
    }

    private Mono<CardBuildTask> writable(Actor actor, String callsignId, String id) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P03)
            .then(readable(actor, callsignId, id));
    }

    private Mono<Actor> originalRunner(CardBuildTask task) {
        if (task.getSpec().createdIdentity() == null) {
            return Mono.error(conflict("原发起账号身份不完整，须人工核对"));
        }
        return access.actorFor(task.getSpec().createdBy())
            .switchIfEmpty(Mono.error(forbidden("原发起账号不存在，须恢复后确认")))
            .flatMap(actor -> accountIdentity(actor)
                .filter(identity -> identity.equals(task.getSpec().createdIdentity()))
                .switchIfEmpty(Mono.error(forbidden("原发起账号身份已变化，不能由同名新账号确认")))
                .then(callsigns.requireOperation(actor, task.getSpec().callsignId(), PermissionNode.P03))
                .thenReturn(actor));
    }

    private Mono<Instant> accountIdentity(Actor actor) {
        return client.fetch(User.class, actor.username())
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getSpec() != null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(user -> user.getMetadata().getCreationTimestamp())
            .switchIfEmpty(Mono.error(forbidden("执行账号不存在或已停用")));
    }

    private Mono<Actor> confirmedRunner(CardBuildTask task) {
        if (task.getRunner() == null || task.getRunnerIdentity() == null) {
            return Mono.error(conflict("原执行者身份不完整，须人工核对"));
        }
        return access.actorFor(task.getRunner())
            .switchIfEmpty(Mono.error(forbidden("原执行者账号不存在，须恢复后继续")))
            .flatMap(actor -> accountIdentity(actor)
                .filter(identity -> identity.equals(task.getRunnerIdentity()))
                .switchIfEmpty(Mono.error(forbidden("原执行者账号身份已变化，不能由同名新账号继续")))
                .then(callsigns.requireOperation(actor, task.getSpec().callsignId(), PermissionNode.P03))
                .thenReturn(actor));
    }

    private Mono<CardBuildTask> flushAudit(CardBuildTask task) {
        if (task.getPendingAudit() == null) { return Mono.just(task); }
        return audit.append(task.getPendingAudit()).then(Mono.defer(() -> {
            task.setPendingAudit(null);
            return operations.write(client.update(task));
        }));
    }

    private Mono<Void> readAudit(CardBuildTask task, Actor actor, String action) {
        return audit.append(event(task, actor.username(), action, "read:" + UUID.randomUUID(), List.of()));
    }

    private static AuditEvent event(CardBuildTask task, String actor, String action,
                                    String suffix, List<AuditEvent.Change> changes) {
        String id = task.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, Instant.now(), actor, task.getSpec().callsignId(),
            "CardBuildTask", id, action, changes);
    }

    private static CardBuildTask.Scope requireScope(CardBuildModels.Create input) {
        if (input == null || input.scope() == null) { throw InputText.invalid("请选择建卡范围"); }
        if (input.scope() == CardBuildTask.Scope.SELECTED) {
            if (input.filters() != null || input.qsoIds() == null) {
                throw InputText.invalid("手选范围须提供 QSO 且不能混用筛选条件");
            }
        } else if (input.qsoIds() != null && !input.qsoIds().isEmpty()) {
            throw InputText.invalid("筛选范围不能混用手选 QSO");
        }
        return input.scope();
    }

    private static QsoQuery filters(CardBuildTask.Filters filters) {
        if (filters == null) { return QsoQuery.page(1, 100); }
        return QsoQuery.of(filters.from(), filters.to(), filters.activityId(), filters.band(),
            filters.mode(), filters.call(), 1, 100);
    }

    private static CardBuildTask.StockSnapshot freeze(CardBuildModels.Stock value) {
        if (value.design().version() == null || value.batch().version() == null) {
            throw conflict("卡款或批次版本未知，无法保存建卡计划");
        }
        var image = value.design().image();
        return new CardBuildTask.StockSnapshot(
            new CardBuildTask.DesignSnapshot(value.design().cardDesignId(),
                value.design().version(), value.design().name(), value.design().purpose(),
                value.design().qsoCapacity(), image == null ? null
                    : new CardImage(image.attachmentName(), image.path())),
            new CardBuildTask.BatchSnapshot(value.batch().batchId(), value.batch().version(),
                value.batch().name(), value.batch().available(), value.batch().occupied()));
    }

    private Mono<CardBuildModels.Stock> thaw(CardBuildTask.StockSnapshot value) {
        var design = value.design();
        var batch = value.batch();
        return images.view(design.image()).map(image -> snapshotView(design, batch, image))
            .defaultIfEmpty(snapshotView(design, batch, null));
    }

    private static CardBuildModels.Stock snapshotView(CardBuildTask.DesignSnapshot design,
                                                      CardBuildTask.BatchSnapshot batch,
                                                      CardImageService.ImageView image) {
        return new CardBuildModels.Stock(new CardBuildModels.Design(design.cardDesignId(),
            design.version(), design.name(), null, design.purpose(), design.qsoCapacity(),
            true, false, false, image), new CardBuildModels.Batch(batch.batchId(), batch.version(),
            design.cardDesignId(), batch.name(), batch.available(), batch.occupied(), false,
            true, false, false));
    }

    private static boolean stockChanged(CardBuildTask.StockSnapshot original, CardBuildModels.Stock current) {
        if (original == null) { return true; }
        return !Objects.equals(original.design().version(), current.design().version())
            || !Objects.equals(original.batch().version(), current.batch().version());
    }

    private static void checkStockVersions(CardBuildModels.Continue input,
                                           CardBuildModels.Stock current, boolean required) {
        if (input == null) { throw InputText.invalid("请提供任务版本"); }
        if (required && (input.designVersion() == null || input.batchVersion() == null)) {
            throw conflict("库存已变化，须明确确认当前卡款与批次版本后继续");
        }
        if ((input.designVersion() != null || input.batchVersion() != null)
            && (!Objects.equals(input.designVersion(), current.design().version())
                || !Objects.equals(input.batchVersion(), current.batch().version()))) {
            throw conflict("卡款或批次版本已变化，请重新核对当前图片、容量和库存");
        }
    }

    private static void requireStockUsable(CardBuildModels.Stock value) {
        String issue = stockIssue(value);
        if (issue != null) { throw conflict(issue); }
    }

    private static String stockIssue(CardBuildModels.Stock value) {
        if (!value.design().enabled() || value.design().deleted()
            || !value.batch().enabled() || value.batch().deleted()
            || value.design().auditPending() || value.batch().auditPending()
            || value.batch().anomaly() || value.batch().available() <= 0) {
            return "当前卡款或批次不可建卡，请处理后再继续";
        }
        if (value.design().purpose() == com.bi1kbu.qsl.card.CardDesign.Purpose.EYEBALL) {
            return "此卡款仅用于眼球业务，不能批量创建 QSL 卡片";
        }
        return null;
    }

    private static String itemId(String taskId, int number) {
        return "card-build-item-" + UUID.nameUUIDFromBytes((taskId + ":" + number)
            .getBytes(StandardCharsets.UTF_8));
    }

    private static String requestId(String taskId, int number) {
        return UUID.nameUUIDFromBytes((taskId + ":card:" + number).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String key(String value) {
        return value == null || value.isBlank() ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    private static void page(int page, int size) {
        if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("分页须从1开始，每页1至100条"); }
    }

    private static void version(CardBuildTask task, Long version) {
        if (version == null || !version.equals(task.getMetadata().getVersion())) {
            throw conflict("建卡任务已变化，请刷新后操作");
        }
    }

    private static String message(Throwable error) {
        return error instanceof ResponseStatusException status && status.getReason() != null
            ? status.getReason() : "处理失败，任务已暂停；请核对服务器日志后继续";
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private static ResponseStatusException notFound(String reason) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, reason);
    }

    private static ResponseStatusException forbidden(String reason) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, reason);
    }

    private record CurrentStock(CardBuildModels.Stock value, String issue) { }
}
