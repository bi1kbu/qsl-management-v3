package com.bi1kbu.qsl.eqsl.send;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
import com.bi1kbu.qsl.eqsl.card.EqslImages;
import com.bi1kbu.qsl.eqsl.card.EqslQsoSource;
import com.bi1kbu.qsl.eqsl.mailtemplate.EqslMailTemplateService;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class EqslSendService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final EqslOperations operations;
    private final CallsignService callsigns;
    private final EqslSendStore store;
    private final EqslSendWorker worker;
    private final EqslCardService cards;
    private final EqslQsoSource sources;
    private final EqslTemplateService templates;
    private final EqslMailTemplateService mail;
    private final EqslImages images;
    public EqslSendService(ReactiveExtensionClient client, EqslOperations operations, CallsignService callsigns, EqslSendStore store,
                           EqslSendWorker worker, EqslCardService cards, EqslQsoSource sources,
                           EqslTemplateService templates, EqslMailTemplateService mail, EqslImages images) {
        this.client = client; this.operations = operations; this.callsigns = callsigns; this.store = store; this.worker = worker;
        this.cards = cards; this.sources = sources; this.templates = templates; this.mail = mail; this.images = images;
    }
    public void start() { worker.start(); }
    public void stop() { worker.stop(); }

    public Mono<EqslSendModels.TaskView> create(Actor actor, String scope, EqslSendModels.Create input) {
        if (input == null || input.items() == null || input.items().isEmpty() || input.items().size() > 100) {
            return Mono.error(InputText.invalid("请选择 1–100 条通联并填写各自邮箱"));
        }
        String imageId = InputText.required(input.imageTemplateId(), "卡图模板", 128);
        String mailId = InputText.required(input.mailTemplateId(), "邮件模板", 128);
        var selections = new ArrayList<EqslSendModels.Selection>(); var ids = new HashSet<String>();
        for (var selection : input.items()) {
            if (selection == null) { throw InputText.invalid("通联和邮箱不能为空"); }
            String qsoId = InputText.required(selection.qsoId(), "通联编号", 128);
            if (!ids.add(qsoId)) { throw InputText.invalid("不能重复选择同一通联"); }
            selections.add(new EqslSendModels.Selection(qsoId, validateRecipient(selection.recipientAddress())));
        }
        String id = RequestIdentity.name("eqsl-send", scope + ":" + actor.username(), input.requestId());
        String digest = RequestIdentity.digest(imageId, mailId, JSON.writeValueAsString(selections));
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03).then(replay(actor, scope, id, digest)))
            .flatMap(task -> view(actor, task)).switchIfEmpty(Mono.defer(() -> Mono.zip(templates.snapshot(actor, scope, imageId), mail.snapshot(actor, scope, mailId))
                .flatMap(pair -> Flux.range(0, selections.size()).concatMap(index -> {
                    var selected = selections.get(index);
                    return sources.read(actor, scope, selected.qsoId()).map(qso -> {
                        var rendered = mail.render(pair.getT2(), qso.data());
                        return new EqslSendTask.Plan(index + 1, qso, pair.getT1(), pair.getT2(), selected.recipientAddress(),
                            rendered.subject(), rendered.body(), rendered.missingFields(), null, null, false);
                    });
                }).collectList()).flatMap(plan -> operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03)
                    .then(replay(actor, scope, id, digest)).switchIfEmpty(Mono.defer(() -> Flux.fromIterable(plan)
                        .concatMap(item -> cards.requireNoCurrent(scope, item.qso().qsoId())).then(newTask(actor, scope, id, digest, plan))))))
                .flatMap(task -> view(actor, task))));
    }

    public Mono<EqslSendModels.TaskView> resend(Actor actor, String scope, String cardId, EqslSendModels.Resend input) {
        if (input == null) { return Mono.error(InputText.invalid("须提供新的发送内容")); }
        String recipient = validateRecipient(input.recipientAddress()); String mailId = InputText.required(input.mailTemplateId(), "邮件模板", 128);
        String id = RequestIdentity.name("eqsl-send", scope + ":" + actor.username(), input.requestId());
        String digest = RequestIdentity.digest(cardId, Objects.toString(input.version()), input.businessRevision(), mailId, recipient,
            Boolean.toString(Boolean.TRUE.equals(input.confirmDuplicateRisk())));
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).then(replay(actor, scope, id, digest))
            .switchIfEmpty(Mono.defer(() -> cards.forSend(actor, scope, cardId).flatMap(card -> {
                EqslCardService.version(card, input.version(), input.businessRevision());
                return cards.requireDuplicateRisk(card, Boolean.TRUE.equals(input.confirmDuplicateRisk()))
                    .then(mail.snapshotForContinuation(actor, scope, mailId)).flatMap(template -> {
                        var snapshot = card.getCurrentSnapshot(); var rendered = mail.render(template, snapshot.qso().data());
                        return newTask(actor, scope, id, digest, List.of(new EqslSendTask.Plan(1, snapshot.qso(), snapshot.template(), template,
                            recipient, rendered.subject(), rendered.body(), rendered.missingFields(), cardId, snapshot, Boolean.TRUE.equals(input.confirmDuplicateRisk()))));
                });
            })))).flatMap(task -> view(actor, task));
    }

    private Mono<EqslSendTask> newTask(Actor actor, String scope, String id, String digest, List<EqslSendTask.Plan> plan) {
        var task = new EqslSendTask(); task.setMetadata(RequestIdentity.metadata(id));
        task.setSpec(new EqslSendTask.Spec(scope, digest, plan, actor.username(), Instant.now())); task.setBusinessRevision(UUID.randomUUID().toString());
        task.setPendingAudit(EqslSendStore.taskEvent(task, actor.username(), "PREPARE", "prepare", null));
        return store.createTask(task);
    }
    private Mono<EqslSendTask> replay(Actor actor, String scope, String id, String digest) {
        return client.fetch(EqslSendTask.class, id).flatMap(task -> {
            if (!scope.equals(task.getSpec().callsignId()) || !actor.username().equals(task.getSpec().createdBy()) || !digest.equals(task.getSpec().requestDigest())) {
                throw conflict("此请求编号已用于其他电子卡发送内容");
            }
            return store.flush(task);
        });
    }

    public Mono<EqslSendModels.TaskView> confirm(Actor actor, String scope, String id, EqslSendModels.Version input) {
        return operations.run(() -> readable(actor, scope, id).doOnNext(task -> {
            version(task, input); if (task.getState() != EqslSendTask.State.DRAFT) { throw conflict("任务已经确认，请查看当前结果"); }
        })).flatMap(task -> worker.identity(actor).flatMap(identity -> checkPlans(actor, task).flatMap(skipped -> operations.run(() ->
            readable(actor, scope, id).flatMap(current -> current.getSpec().plan().stream().anyMatch(plan -> plan.existingCardId() == null)
                ? callsigns.requireOperation(actor, scope, PermissionNode.P03).thenReturn(current) : Mono.just(current)).flatMap(current -> {
                version(current, input);
                if (!worker.available()) { throw conflict("电子卡后台尚未启动，请稍后确认"); }
                current.setRunner(actor.username()); current.setRunnerIdentity(identity); current.setConfirmedAt(Instant.now());
                current.setState(EqslSendTask.State.RUNNING); current.setSession(worker.session()); current.setReason(null);
                current.setBusinessRevision(UUID.randomUUID().toString());
                current.setPendingAudit(EqslSendStore.taskEvent(current, actor.username(), "CONFIRM", "confirm", "DRAFT"));
                return store.updateTask(current).flatMap(saved -> Flux.fromIterable(skipped).concatMap(skip ->
                    store.saveItem(saved, skip.number(), EqslSendItem.State.SKIPPED, null, null, skip.reason())).then(Mono.just(saved)))
                    .doOnNext(saved -> worker.launch(id));
            }))))).flatMap(task -> view(actor, task));
    }
    private Mono<List<Skipped>> checkPlans(Actor actor, EqslSendTask task) {
        return Flux.fromIterable(task.getSpec().plan()).concatMap(plan -> {
            if (plan.existingCardId() != null) {
                return operations.run(() -> cards.forSend(actor, task.getSpec().callsignId(), plan.existingCardId()).flatMap(card -> {
                    if (!card.getCurrentSnapshot().snapshotId().equals(plan.existingSnapshot().snapshotId())) { throw conflict("电子卡已覆盖，请重新预览发送内容"); }
                    return cards.requireDuplicateRisk(card, plan.confirmDuplicateRisk());
                })).then(Mono.<Skipped>empty());
            }
            return callsigns.requireOperation(actor, task.getSpec().callsignId(), PermissionNode.P03)
                .then(sources.verifyAndCommit(actor, task.getSpec().callsignId(), plan.qso(), () -> operations.run(() ->
                    cards.requireNoCurrent(task.getSpec().callsignId(), plan.qso().qsoId()))))
                .then(Mono.<Skipped>empty()).onErrorResume(EqslQsoSource.SourceChanged.class,
                    error -> Mono.just(new Skipped(plan.number(), error.getReason())))
                .onErrorResume(EqslCardService.CurrentCardExists.class, error -> Mono.just(new Skipped(plan.number(), error.getReason())));
        }).collectList();
    }

    public Mono<EqslSendModels.TaskView> resume(Actor actor, String scope, String id, EqslSendModels.Version input) {
        return operations.run(() -> readable(actor, scope, id).flatMap(task -> {
            version(task, input);
            if (task.getState() == EqslSendTask.State.DRAFT) { throw conflict("任务尚未确认"); }
            if (worker.active(id)) { throw conflict("任务仍在后台运行，请等当前卡完成"); }
            if (task.getState() == EqslSendTask.State.COMPLETED) { return store.flush(task); }
            if (!worker.available()) { throw conflict("电子卡后台尚未启动"); }
            return worker.runner(task).then(recover(task)).flatMap(saved -> {
                String previous = saved.getState().name(); saved.setState(EqslSendTask.State.RUNNING); saved.setSession(worker.session()); saved.setReason(null);
                saved.setBusinessRevision(UUID.randomUUID().toString());
                saved.setPendingAudit(EqslSendStore.taskEvent(saved, actor.username(), "CONTINUE", "continue:" + UUID.randomUUID(), previous));
                return store.updateTask(saved).doOnNext(ignored -> worker.launch(id));
            });
        })).flatMap(task -> view(actor, task));
    }
    public Mono<EqslSendModels.TaskView> pause(Actor actor, String scope, String id, EqslSendModels.Version input) {
        return operations.run(() -> readable(actor, scope, id).flatMap(task -> {
            version(task, input); if (task.getState() != EqslSendTask.State.RUNNING) { throw conflict("任务当前未运行"); }
            task.setState(EqslSendTask.State.PAUSED); task.setReason("操作员已暂停任务，当前在途邮件仍会记录结果");
            task.setBusinessRevision(UUID.randomUUID().toString());
            task.setPendingAudit(EqslSendStore.taskEvent(task, actor.username(), "PAUSE", "pause:" + UUID.randomUUID(), "RUNNING"));
            return store.updateTask(task);
        })).flatMap(task -> view(actor, task));
    }
    public Mono<EqslSendModels.TaskView> retryAudit(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireCardAuditRecovery(actor, scope).then(require(scope, id)).flatMap(task -> {
            if (worker.active(id)) { throw conflict("请等待当前发送完成再补记"); }
            return recover(task);
        })).flatMap(task -> view(actor, task));
    }
    private Mono<EqslSendTask> recover(EqslSendTask task) {
        return store.flush(task).flatMap(saved -> Flux.fromIterable(saved.getSpec().plan()).concatMap(plan ->
            store.attempt(saved.getMetadata().getName(), plan.number()).flatMap(store::interrupted)
                .flatMap(attempt -> store.reconcile(saved, attempt)).then(store.item(saved.getMetadata().getName(), plan.number()).flatMap(store::flush)))
            .then(Mono.just(saved)));
    }

    public Mono<EqslSendModels.TaskView> get(Actor actor, String scope, String id) {
        return operations.run(() -> readable(actor, scope, id)).flatMap(task -> view(actor, task));
    }
    public Mono<EqslSendModels.Tasks> list(Actor actor, String scope, int page, int size) {
        page(page, size);
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).then(client.listBy(EqslSendTask.class,
                ListOptions.builder().andQuery(equal("spec.callsignId", scope)).build(), PageRequestImpl.of(page, size,
                    Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")))))
            .flatMap(result -> Flux.fromIterable(result.getItems()).filter(task -> scope.equals(task.getSpec().callsignId()))
                .concatMap(task -> view(actor, task)).collectList().map(items -> new EqslSendModels.Tasks(items, page, size, result.getTotal()))));
    }
    public Mono<EqslSendModels.Items> items(Actor actor, String scope, String id, int page, int size) {
        page(page, size);
        return operations.run(() -> readable(actor, scope, id).flatMap(task -> Flux.fromIterable(task.getSpec().plan().stream()
                .skip((long) (page - 1) * size).limit(size).toList()).concatMap(plan -> itemView(task, plan)).collectList()
            .map(items -> new EqslSendModels.Items(items, page, size, task.getSpec().plan().size()))));
    }
    public Mono<byte[]> preview(Actor actor, String scope, String id, int number) {
        return operations.run(() -> readable(actor, scope, id).flatMap(task -> {
            var plan = task.getSpec().plan().stream().filter(value -> value.number() == number).findFirst().orElseThrow(() -> conflict("任务中不存在此项"));
            return frozenPng(task, plan).flatMap(images::read)
                .switchIfEmpty(Mono.defer(() -> templates.renderSnapshot(plan.imageTemplate(), plan.qso().data())));
        }));
    }
    private Mono<EqslSendTask> readable(Actor actor, String scope, String id) { return callsigns.requireCardContinuation(actor, scope).then(require(scope, id)); }
    private Mono<EqslSendTask> require(String scope, String id) {
        return client.fetch(EqslSendTask.class, id).filter(task -> scope.equals(task.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此电子卡任务")));
    }

    private Mono<EqslSendModels.TaskView> view(Actor actor, EqslSendTask task) {
        return callsigns.requireCardContinuation(actor, task.getSpec().callsignId())
            .flatMap(instance -> callsigns.cardPermissions(actor, instance)).flatMap(permissions -> Flux.fromIterable(task.getSpec().plan())
            .concatMap(plan -> itemStatus(task.getMetadata().getName(), plan.number())).collectList().map(states -> {
                int[] count = new int[EqslSendItem.State.values().length]; states.forEach(status -> count[status.state().ordinal()]++);
                var state = effectiveState(task); boolean pending = task.getPendingAudit() != null || states.stream().anyMatch(ItemStatus::auditPending);
                boolean requiresNewCard = task.getSpec().plan().stream().anyMatch(plan -> plan.existingCardId() == null);
                return new EqslSendModels.TaskView(task.getMetadata().getName(), task.getSpec().callsignId(), task.getMetadata().getVersion(), task.getBusinessRevision(), state,
                    state != task.getState() ? "后台或恢复已中断，须人工继续；在途结果将核对为未知" : task.getReason(), task.getSpec().createdBy(), task.getSpec().createdAt(),
                    task.getRunner(), task.getConfirmedAt(), new EqslSendModels.Counts(states.size(), count[0], count[1], count[2], count[3], count[4], count[5], count[6]),
                    pending, !pending && state == EqslSendTask.State.DRAFT && (!requiresNewCard || permissions.p03Operate()),
                    !pending && state == EqslSendTask.State.PAUSED && !worker.active(task.getMetadata().getName()),
                    !pending && state == EqslSendTask.State.RUNNING);
            }));
    }
    private Mono<ItemStatus> itemStatus(String taskId, int number) {
        return store.item(taskId, number).map(item -> new ItemStatus(item.getState(), item.getPendingAudit() != null))
            .defaultIfEmpty(new ItemStatus(EqslSendItem.State.WAITING, false)).flatMap(item -> store.attempt(taskId, number)
                .map(attempt -> new ItemStatus(EqslSendItem.State.valueOf(attempt.getState().name()), item.auditPending() || attempt.getPendingAudit() != null))
                .defaultIfEmpty(item));
    }
    private EqslSendTask.State effectiveState(EqslSendTask task) {
        return task.getState() == EqslSendTask.State.RUNNING && (!worker.session().equals(task.getSession()) || !worker.active(task.getMetadata().getName()))
            ? EqslSendTask.State.PAUSED : task.getState();
    }
    private Mono<EqslSendModels.ItemView> itemView(EqslSendTask task, EqslSendTask.Plan plan) {
        return store.attempt(task.getMetadata().getName(), plan.number()).flatMap(attempt -> cards.imageView(attempt.getSpec().cardSnapshot().png())
            .map(image -> new EqslSendModels.ItemView(plan.number(), EqslSendModels.QsoSummary.from(plan.qso()), plan.recipientAddress(),
                plan.subject(), plan.body(), plan.missingFields(), plan.imageTemplate().name(), plan.mailTemplate().name(),
                EqslSendItem.State.valueOf(attempt.getState().name()), attempt.getReason(), attempt.getSpec().cardId(), attempt.getMetadata().getName(), image)))
            .switchIfEmpty(Mono.defer(() -> store.item(task.getMetadata().getName(), plan.number()).flatMap(item ->
                frozenPng(task, plan).flatMap(cards::imageView).map(image -> itemView(plan, item, image))
                    .defaultIfEmpty(itemView(plan, item, null))).defaultIfEmpty(itemView(plan, null, null))));
    }
    private Mono<EqslCard.Png> frozenPng(EqslSendTask task, EqslSendTask.Plan plan) {
        return store.attempt(task.getMetadata().getName(), plan.number()).map(attempt -> attempt.getSpec().cardSnapshot().png())
            .switchIfEmpty(Mono.defer(() -> plan.existingSnapshot() != null ? Mono.just(plan.existingSnapshot().png())
                : cards.find(task.getSpec().callsignId(), EqslSendStore.cardId(task.getMetadata().getName(), plan.number())).flatMap(card -> {
                String snapshotId = EqslSendStore.snapshotId(task.getMetadata().getName(), plan.number());
                return Mono.justOrEmpty(java.util.stream.Stream.concat(java.util.stream.Stream.of(card.getCurrentSnapshot()),
                    card.getRetainedSnapshots().stream()).filter(snapshot -> snapshotId.equals(snapshot.snapshotId())).findFirst()).map(EqslCard.Snapshot::png);
            })));
    }
    private static EqslSendModels.ItemView itemView(EqslSendTask.Plan plan, EqslSendItem item, com.bi1kbu.qsl.card.CardImageService.ImageView image) {
        return new EqslSendModels.ItemView(plan.number(), EqslSendModels.QsoSummary.from(plan.qso()), plan.recipientAddress(), plan.subject(), plan.body(),
            plan.missingFields(), plan.imageTemplate().name(), plan.mailTemplate().name(), item == null ? EqslSendItem.State.WAITING : item.getState(),
            item == null ? null : item.getReason(), item == null ? null : item.getCardId(), item == null ? null : item.getAttemptId(), image);
    }
    private static void version(EqslSendTask task, EqslSendModels.Version input) {
        if (input == null || input.version() == null || input.version() < 0 || input.businessRevision() == null || input.businessRevision().isBlank()) { throw InputText.invalid("须提供任务版本和业务修订标识"); }
        if (task.getPendingAudit() != null) { throw conflict("任务审计待补，请先补记"); }
        if (!input.version().equals(task.getMetadata().getVersion()) || !input.businessRevision().equals(task.getBusinessRevision())) { throw conflict("任务已改变，请重新读取"); }
    }
    public static String validateRecipient(String input) {
        if (input != null && input.codePoints().anyMatch(Character::isISOControl)) { throw InputText.invalid("须提供一个有效收件邮箱"); }
        String value = InputText.required(input, "收件邮箱", 320);
        try {
            var parsed = InternetAddress.parse(value, true);
            if (parsed.length != 1 || parsed[0].isGroup() || parsed[0].getPersonal() != null || !value.equals(parsed[0].getAddress())) { throw InputText.invalid("须提供一个有效收件邮箱"); }
            parsed[0].validate(); return value;
        } catch (AddressException error) { throw InputText.invalid("须提供一个有效收件邮箱"); }
    }
    public static void normalizeRestored(EqslSendTask task) {
        if (task.getState() == EqslSendTask.State.RUNNING) { task.setState(EqslSendTask.State.PAUSED); task.setReason("备份恢复后须人工核对并继续，未自动发信"); }
        task.setSession(null);
    }
    private static void page(int page, int size) { if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("分页参数须为正整数，每页最多100项"); } }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private record Skipped(int number, String reason) { }
    private record ItemStatus(EqslSendItem.State state, boolean auditPending) { }
}
