package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.backup.QslMaintenance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.card.EqslQsoSource;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;

/** One site-wide queue; only explicit confirmation/continuation can enqueue a task. */
@Component
public class EqslSendWorker {
    private static final Logger LOG = LoggerFactory.getLogger(EqslSendWorker.class);
    private final ReactiveExtensionClient client;
    private final EqslOperations operations;
    private final QslMaintenance maintenance;
    private final CallsignService callsigns;
    private final AccessControl access;
    private final EqslSendStore store;
    private final EqslCardService cards;
    private final EqslQsoSource sources;
    private final EqslTemplateService templates;
    private final EqslImages images;
    private final EqslDeliveryGateway delivery;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private volatile String session = UUID.randomUUID().toString();
    private final EqslSendPacing pacing = new EqslSendPacing();
    private ExecutorService executor;
    private volatile boolean started;
    private Sinks.One<Void> stopped = Sinks.one();

    public EqslSendWorker(ReactiveExtensionClient client, EqslOperations operations, QslMaintenance maintenance,
                          CallsignService callsigns, AccessControl access, EqslSendStore store, EqslCardService cards,
                          EqslQsoSource sources, EqslTemplateService templates, EqslImages images, EqslDeliveryGateway delivery) {
        this.client = client; this.operations = operations; this.maintenance = maintenance; this.callsigns = callsigns;
        this.access = access; this.store = store; this.cards = cards; this.sources = sources;
        this.templates = templates; this.images = images; this.delivery = delivery;
    }
    public synchronized void start() {
        if (started) { return; }
        if (executor != null && !executor.isTerminated()) { throw new IllegalStateException("电子卡后台尚未停止，不能启动新的执行会话"); }
        session = UUID.randomUUID().toString();
        stopped = Sinks.one();
        executor = Executors.newSingleThreadExecutor(action -> { var thread = new Thread(action, "qsl-eqsl-send"); thread.setDaemon(true); return thread; });
        started = true;
    }
    public synchronized void stop() {
        started = false; stopped.tryEmitEmpty();
        if (executor == null) { return; }
        executor.shutdown();
        try {
            // Do not unload Extension schemes while an admitted SMTP attempt is persisting its result.
            // SMTP has bounded connect/read/write/close timeouts; an abnormal overrun fails shutdown.
            if (!executor.awaitTermination(120, TimeUnit.SECONDS)) {
                throw new IllegalStateException("电子卡在途操作尚未结束，不能卸载插件；请等待后重试停止");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待电子卡在途结果保存时中断，插件尚不能卸载");
        }
    }
    public boolean available() { return started; }
    public String session() { return session; }
    public boolean active(String id) { return queued.contains(id); }

    public void launch(String id) {
        if (!started) { throw unavailable("电子卡后台尚未启动，请稍后人工继续"); }
        if (!queued.add(id)) { return; }
        try {
            executor.execute(() -> {
                try {
                    while (started) {
                        pacing.awaitNext();
                        if (!started) { break; }
                        boolean processed = true;
                        try { processed = Boolean.TRUE.equals(step(id).block()); }
                        finally { if (processed) { pacing.completed(); } }
                        if (!processed) { break; }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    pauseSafely(id, "后台中断，请人工继续");
                } catch (Exception failure) {
                    // Never log SMTP exceptions or persisted payloads: these may contain private mail data.
                    pauseSafely(id, safeReason(failure));
                } finally { queued.remove(id); }
            });
        } catch (RuntimeException failure) { queued.remove(id); throw failure; }
    }

    Mono<Boolean> step(String id) {
        var admitted = new AtomicBoolean(); var stopSignal = stopped;
        return maintenance.background(() -> {
            admitted.set(true);
            return client.get(EqslSendTask.class, id).flatMap(task -> {
                if (task.getState() != EqslSendTask.State.RUNNING || !session.equals(task.getSession())) { return Mono.just(false); }
                return operations.run(() -> store.flush(task)).flatMap(saved -> runner(saved).flatMap(actor ->
                    Flux.fromIterable(saved.getSpec().plan()).filter(plan -> saved.includesItem(plan.number()))
                        .concatMap(plan -> store.item(id, plan.number())
                            .map(item -> new Next(plan, item.terminal() || (saved.kind() == EqslSendTask.Kind.BUILD
                                && item.getState() == EqslSendItem.State.GENERATED && item.getPendingAudit() == null)))
                            .defaultIfEmpty(new Next(plan, false)))
                        .filter(next -> !next.terminal()).next()
                        .flatMap(next -> process(saved, next.plan(), actor)
                            .onErrorResume(EqslQsoSource.SourceChanged.class, changed -> operations.run(() ->
                                store.saveItem(saved, next.plan().number(), EqslSendItem.State.SKIPPED, null, null, changed.getReason())).then())
                            .onErrorResume(EqslCardService.CurrentCardExists.class, existing -> operations.run(() ->
                                store.saveItem(saved, next.plan().number(), EqslSendItem.State.SKIPPED, null, null, existing.getReason())).then())
                            .thenReturn(true))
                        .switchIfEmpty(operations.run(() -> client.get(EqslSendTask.class, id).flatMap(current -> {
                            if (current.getState() != EqslSendTask.State.RUNNING) { return Mono.just(false); }
                            current.setState(EqslSendTask.State.COMPLETED); current.setReason(null);
                            current.setBusinessRevision(UUID.randomUUID().toString());
                            current.setPendingAudit(EqslSendStore.taskEvent(current, actor.username(), "COMPLETE", "complete", "RUNNING"));
                            return store.updateTask(current).thenReturn(false);
                        })))));
            });
        }).onErrorResume(TaskPaused.class, ignored -> Mono.just(false))
            .takeUntilOther(stopSignal.asMono().then(Mono.defer(() -> admitted.get() ? Mono.never() : Mono.empty())));
    }

    private Mono<Void> process(EqslSendTask task, EqslSendTask.Plan plan, Actor actor) {
        if (task.kind() == EqslSendTask.Kind.BUILD) {
            return obtainCard(task, plan, actor).then();
        }
        if (task.kind() != EqslSendTask.Kind.SEND) {
            return Mono.error(unavailable("这是旧流程的记录，请从制卡或发卡菜单办理"));
        }
        String taskId = task.getMetadata().getName();
        // A terminal attempt outranks a missing item receipt. It must never pass through SMTP again.
        return operations.run(() -> store.attempt(taskId, plan.number()).flatMap(attempt -> store.interrupted(attempt)
                .flatMap(saved -> store.reconcile(task, saved))).map(ignored -> true))
            .defaultIfEmpty(false).flatMap(replayed -> replayed ? Mono.empty() : delivery.prepare().flatMap(sender ->
                obtainCard(task, plan, actor).flatMap(card -> begin(task, plan, actor, card, sender))
                    .flatMap(sending -> transmit(task, plan, sender, sending))));
    }

    private Mono<Sending> begin(EqslSendTask task, EqslSendTask.Plan plan, Actor actor,
                                EqslCard card, EqslDeliveryGateway.Prepared sender) {
        return operations.run(() -> requireRunning(task).then(runner(task))
            .then(cards.forSend(actor, task.getSpec().callsignId(), card.getMetadata().getName())).flatMap(current -> {
                if (!current.getCurrentSnapshot().snapshotId().equals(card.getCurrentSnapshot().snapshotId())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "电子卡快照已变化，请重新预览");
                }
                return cards.requireDuplicateRisk(current, plan.confirmDuplicateRisk()).then(images.read(card.getCurrentSnapshot().png())).flatMap(bytes -> {
                    var attempt = new EqslSendAttempt(); String taskId = task.getMetadata().getName();
                    attempt.setMetadata(RequestIdentity.metadata(EqslSendStore.attemptId(taskId, plan.number())));
                    attempt.setSpec(new EqslSendAttempt.Spec(task.getSpec().callsignId(), card.getMetadata().getName(), taskId,
                        plan.number(), card.getCurrentSnapshot(), plan.mailTemplate(), plan.recipientAddress(), plan.subject(), plan.body(),
                        sender.senderAddress(), sender.senderDisplayName(), actor.username(), Instant.now()));
                    attempt.setPendingAudit(EqslSendStore.attemptEvent(attempt, "SEND_BEGIN", "begin", null, "SENDING"));
                    return store.createAttempt(attempt).flatMap(saved -> store.saveItem(task, plan.number(), EqslSendItem.State.SENDING,
                        card.getMetadata().getName(), saved.getMetadata().getName(), null).thenReturn(new Sending(saved, bytes)));
                });
            }));
    }

    private Mono<Void> transmit(EqslSendTask task, EqslSendTask.Plan plan, EqslDeliveryGateway.Prepared sender, Sending sending) {
        // SEND_BEGIN is durable before leaving the gate. From here a pause lets this one attempt settle.
        return Mono.defer(() -> sender.send(new EqslSmtpSender.Delivery(plan.recipientAddress(), plan.subject(), plan.body(),
                EqslImages.fileName(sending.attempt().getSpec().cardSnapshot().qso()), sending.bytes())))
            .switchIfEmpty(Mono.error(new IllegalStateException("邮件适配未返回结果")))
            .onErrorReturn(new EqslSmtpSender.Result(EqslSmtpSender.Outcome.UNKNOWN,
                EqslSmtpSender.Reason.SEND_OUTCOME_UNKNOWN, null, null, false))
            .flatMap(result -> operations.run(() -> store.finish(sending.attempt(), result).flatMap(saved -> store.reconcile(task, saved)))
                .then(Mono.defer(() -> result.reason() == EqslSmtpSender.Reason.CONNECTION_FAILED
                    || result.reason() == EqslSmtpSender.Reason.PREPARATION_FAILED
                    ? Mono.error(unavailable("系统邮件连接、认证或准备失败，请检查配置后人工继续")) : Mono.empty())));
    }

    private Mono<Void> requireRunning(EqslSendTask task) {
        return client.get(EqslSendTask.class, task.getMetadata().getName()).flatMap(current ->
            started && current.getState() == EqslSendTask.State.RUNNING && session.equals(current.getSession())
                ? Mono.empty() : Mono.error(new TaskPaused()));
    }

    private Mono<EqslCard> obtainCard(EqslSendTask task, EqslSendTask.Plan plan, Actor actor) {
        String scope = task.getSpec().callsignId(); String taskId = task.getMetadata().getName();
        if (task.kind() == EqslSendTask.Kind.SEND && (plan.existingCardId() == null || plan.existingSnapshot() == null)) {
            return Mono.error(unavailable("发送任务缺少已制卡快照，请核对原卡后重建发送任务"));
        }
        String cardId = plan.existingCardId() == null ? EqslSendStore.cardId(taskId, plan.number()) : plan.existingCardId();
        return operations.run(() -> requireRunning(task).then(cards.find(scope, cardId)).flatMap(card -> cards.flushAudit(card).flatMap(saved -> {
            if (saved.getVoided() || !plan.qso().qsoId().equals(saved.getSpec().qsoId())
                || plan.existingSnapshot() != null && !plan.existingSnapshot().snapshotId().equals(saved.getCurrentSnapshot().snapshotId())
                || plan.existingSnapshot() == null && (!EqslSendStore.snapshotId(taskId, plan.number()).equals(saved.getCurrentSnapshot().snapshotId())
                    || !EqslCardService.snapshotDigest(plan.qso(), plan.imageTemplate()).equals(saved.getCurrentSnapshot().requestDigest()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "原电子卡已作废或快照改变，请重新预览");
            }
            return callsigns.requireCardContinuation(actor, scope).thenReturn(saved);
        }))).switchIfEmpty(Mono.defer(() -> {
            if (plan.existingCardId() != null) { return Mono.error(unavailable("原电子卡不存在，请核对恢复结果")); }
            return callsigns.requireOperation(actor, scope, PermissionNode.P03)
                .then(sources.verifyAndCommit(actor, scope, plan.qso(), () -> operations.run(() -> cards.requireNoCurrent(scope, plan.qso().qsoId()))))
                .then(templates.renderSnapshot(plan.imageTemplate(), plan.qso().data()))
                .flatMap(bytes -> operations.run(() -> images.save(actor,
                    EqslCardService.attachmentName(EqslSendStore.snapshotId(taskId, plan.number())), plan.qso(), bytes)))
                .flatMap(png -> sources.verifyAndCommit(actor, scope, plan.qso(), () -> operations.run(() ->
                    requireRunning(task).then(cards.commitNew(actor, scope, cardId, new EqslCard.Snapshot(EqslSendStore.snapshotId(taskId, plan.number()),
                        EqslCardService.snapshotDigest(plan.qso(), plan.imageTemplate()), plan.qso(), plan.imageTemplate(), png, actor.username(), Instant.now()))))));
        })).flatMap(card -> operations.run(() -> store.saveItem(task, plan.number(), EqslSendItem.State.GENERATED,
            cardId, null, null)).thenReturn(card));
    }

    public Mono<Actor> runner(EqslSendTask task) {
        if (task.getRunner() == null || task.getRunnerIdentity() == null) { return Mono.error(unavailable("原执行身份缺失，请核对任务")); }
        return access.actorFor(task.getRunner()).filter(Actor::operator)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "原执行账号已停用或不再具有资格")))
            .flatMap(actor -> identity(actor).filter(task.getRunnerIdentity()::equals)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "原执行账号身份已改变，不能由同名账号续办")))
                .then(callsigns.requireCardContinuation(actor, task.getSpec().callsignId())).thenReturn(actor));
    }
    public Mono<Instant> identity(Actor actor) {
        return client.fetch(User.class, actor.username()).filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getSpec() != null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .mapNotNull(user -> user.getMetadata().getCreationTimestamp())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "执行账号不存在、已停用或身份不完整")));
    }
    private void pauseSafely(String id, String reason) {
        try {
            operations.run(() -> client.get(EqslSendTask.class, id).flatMap(store::flush).flatMap(task -> {
                if (task.getState() != EqslSendTask.State.RUNNING) { return Mono.just(task); }
                task.setState(EqslSendTask.State.PAUSED); task.setReason(reason); task.setBusinessRevision(UUID.randomUUID().toString());
                task.setPendingAudit(EqslSendStore.taskEvent(task, task.getRunner(), "PAUSE", "pause:" + UUID.randomUUID(), "RUNNING"));
                return store.updateTask(task);
            })).block();
        } catch (Exception failure) { LOG.error("Electronic-card task {} requires manual recovery; pause persistence was unavailable", id); }
    }
    private static String safeReason(Throwable failure) {
        if (failure instanceof ResponseStatusException response && response.getReason() != null) { return response.getReason(); }
        return "电子卡办理中断，请核对图片、配置和持久结果后人工继续";
    }
    private static ResponseStatusException unavailable(String message) { return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message); }
    private record Next(EqslSendTask.Plan plan, boolean terminal) { }
    private record Sending(EqslSendAttempt attempt, byte[] bytes) { }
    private static final class TaskPaused extends RuntimeException { }
}
