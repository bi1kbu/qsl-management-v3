package com.bi1kbu.qsl.application;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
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
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.annotation.JsonDeserialize;

/** A small persistent plan per application; every card owns its own recoverable creation. */
@Component
public class ApplicationFulfilmentService {
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationFulfilmentService.class);
    private final ReactiveExtensionClient client;
    private final ApplicationOperations operations;
    private final CallsignService callsigns;
    private final AccessControl access;
    private final ApplicationSubmissionService submissions;
    private final ApplicationSourceChanges sources;
    private final QsoOperations qsos;
    private final StockService stock;
    private final CardService cards;
    private final AuditWriter audit;
    private final ApplicationNotificationService notifications;
    private final String session = UUID.randomUUID().toString();
    private final Set<String> jobs = ConcurrentHashMap.newKeySet();
    private ExecutorService executor;
    private volatile boolean started;

    public ApplicationFulfilmentService(ReactiveExtensionClient client, ApplicationOperations operations,
        CallsignService callsigns, AccessControl access, ApplicationSubmissionService submissions,
        ApplicationSourceChanges sources, QsoOperations qsos, StockService stock, CardService cards, AuditWriter audit,
        ApplicationNotificationService notifications) {
        this.client = client;
        this.operations = operations;
        this.callsigns = callsigns;
        this.access = access;
        this.submissions = submissions;
        this.sources = sources;
        this.qsos = qsos;
        this.stock = stock;
        this.cards = cards;
        this.audit = audit;
        this.notifications = notifications;
    }

    public record Confirm(@JsonDeserialize(using = IntegerInput.class) Long version,
                          @JsonDeserialize(contentUsing = IntegerInput.class) Map<String, Long> designVersions) { }
    public record EndItem(@JsonDeserialize(using = IntegerInput.class) Long version,
                          @JsonDeserialize(using = IntegerInput.class) Long number, String reason) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(ApplicationAllocation plan, ApplicationFulfilment.Result result) { }
    public record ReservationPlan(int reservedCards, int plannedCards) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(ApplicationReadModels.Summary application, String runner, Instant startedAt,
                       ApplicationFulfilment.State state, String reason, boolean endPending, boolean hasCreatedCards,
                       ReservationPlan reservationPlan, List<Item> items, List<StockModels.DesignView> designs) { }

    public synchronized void start() {
        if (started) { return; }
        executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "qsl-application-cards");
            thread.setDaemon(true);
            return thread;
        });
        started = true;
    }

    public void stop() {
        started = false;
        if (executor != null) {
            executor.shutdown();
            try { executor.awaitTermination(10, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }

    public Mono<View> preview(Actor actor, String scope, String id) {
        return operations.run(() -> writable(actor, scope, id).flatMap(value ->
            audit.append(event(value, actor.username(), "READ_APPLICATION_BUILD", List.of()))
                .then(view(actor, value))));
    }

    /** First confirmation and manual continuation use fresh design previews and the original runner. */
    public Mono<View> confirm(Actor actor, String scope, String id, Confirm input) {
        return notifications.complete(attempt -> operations.run(() -> writable(actor, scope, id).flatMap(value -> {
            if (!started) { throw conflict("申请建卡服务尚未就绪"); }
            if (input == null) { throw InputText.invalid("须提供申请与卡款的当前版本"); }
            if (jobs.contains(id)) { throw conflict("此申请正在建卡，请等待逐卡结果"); }
            if (!Objects.equals(input.version(), value.getMetadata().getVersion())) {
                throw conflict("申请已变化，请重新读取后确认");
            }
            return finishPending(value).flatMap(checked -> actualCards(checked).collectList().flatMap(cards -> {
                var saved = ApplicationFulfilmentPlanning.inspect(checked, cards);
                if (checked.getFulfilment() == null && saved.createdItems().stream()
                    .anyMatch(number -> result(checked, number) == null)) {
                    throw conflict("既有卡片结果待核对，不能另起执行会话");
                }
                return sources.rejectChangedInOperation(checked, attempt).flatMap(ready -> {
                    if (ready.getState() == CardApplication.State.COMPLETED) { return Mono.just(ready); }
                    requireApproved(ready);
                    return firstQslPlan(ready)
                        ? qsos.run(() -> validateUncreatedSources(ready, saved)
                            .then(Mono.defer(() -> confirmReady(actor, ready, saved, input.designVersions()))))
                        : confirmReady(actor, ready, saved, input.designVersions());
                });
            }));
        }).doOnNext(this::launch))).flatMap(value -> operations.run(() -> view(actor, value)));
    }

    public Mono<View> endItem(Actor actor, String scope, String id, EndItem input) {
        return operations.run(() -> writable(actor, scope, id).flatMap(value -> {
            if (input == null || input.number() == null || input.number() < 1 || input.number() > Integer.MAX_VALUE) { throw InputText.invalid("须选择尚未建卡项"); }
            if (!Objects.equals(input.version(), value.getMetadata().getVersion())) {
                throw conflict("申请已变化，请重新读取后操作");
            }
            var pending = value.getPendingEnd();
            if (pending != null && (pending.number() != input.number().intValue()
                || !pending.reason().equals(InputText.required(input.reason(), "结束办理原因", 2000)))) {
                throw conflict("请先继续原结束办理，不可替换已经保存的项或原因");
            }
            return finishPending(value).flatMap(ready -> pending == null ? endReady(actor, ready, input) : Mono.just(ready));
        }).flatMap(this::completeIfFinished).flatMap(value -> view(actor, value)));
    }

    private Mono<CardApplication> endReady(Actor actor, CardApplication value, EndItem input) {
        requireApproved(value);
        if (value.getFulfilment() == null) { throw conflict("尚未开始建卡，请通过审核流程处理整份申请"); }
        if (jobs.contains(value.getMetadata().getName()) || value.getPendingEnd() != null) { throw conflict("存在正在执行的办理，请先完成或继续原操作"); }
        var allocation = allocation(value, input.number().intValue());
        if (result(value, allocation.number()) != null) { throw conflict("此项已经有办理结果，不能再次结束"); }
        String reason = InputText.required(input.reason(), "结束办理原因", 2000);
        return actualCards(value).filter(card -> card.getApplicationSource().item() == allocation.number())
            .hasElements().flatMap(exists -> {
                if (exists) { return Mono.error(conflict("此项已经创建过实体卡，请继续恢复该结果，不能释放申请预占")); }
                var now = Instant.now();
                value.setPendingEnd(new ApplicationFulfilment.PendingEnd(allocation.number(), reason, actor.username(), now));
                value.setPendingAudit(event(value, actor.username(), "END_APPLICATION_ITEM", List.of(
                    new AuditEvent.Change("item", null, Integer.toString(allocation.number())),
                    new AuditEvent.Change("reason", null, reason))));
                return operations.write(client.update(value)).flatMap(this::finishPending);
            });
    }

    private void launch(CardApplication value) {
        var run = value.getFulfilment();
        String id = value.getMetadata().getName();
        if (run == null || run.state() != ApplicationFulfilment.State.RUNNING
            || !session.equals(run.session()) || !jobs.add(id)) { return; }
        try {
            executor.submit(() -> {
                try { execute(id); }
                catch (RuntimeException failure) {
                    try { pause(id, failure).block(); }
                    catch (RuntimeException pauseFailure) {
                        LOG.error("Application card task {} could not persist its paused state", id, pauseFailure);
                    }
                } finally { jobs.remove(id); }
            });
        } catch (RuntimeException failure) { jobs.remove(id); throw failure; }
    }

    private void execute(String id) {
        var initial = client.get(CardApplication.class, id).block();
        if (initial == null) { throw conflict("申请已不存在"); }
        for (var planned : initial.getAllocations()) {
            if (!started) { return; }
            operations.run(() -> client.get(CardApplication.class, id).flatMap(value ->
                finishPending(value).flatMap(ready -> runner(ready).flatMap(actor -> {
                    requireApproved(ready);
                    if (ready.getFulfilment().state() != ApplicationFulfilment.State.RUNNING) {
                        return Mono.error(conflict("建卡已暂停"));
                    }
                    if (result(ready, planned.number()) != null) { return Mono.just(ready); }
                    String revision = ready.getFulfilment().designs().stream()
                        .filter(design -> design.cardDesignId().equals(planned.cardDesignId()))
                        .findFirst().orElseThrow(() -> conflict("建卡计划缺少卡款核对结果")).businessRevision();
                    return cards.createReservedWithinOperation(actor, ready.getSpec().callsignId(),
                        new ApplicationFulfilment.ReservedCard(id, planned.number(), revision)).flatMap(card -> {
                            var results = new ArrayList<>(ready.getItemResults());
                            results.add(new ApplicationFulfilment.Result(planned.number(), ApplicationFulfilment.ItemState.CREATED,
                                card.cardId(), null, card.createdBy(), card.createdAt()));
                            ready.setItemResults(results);
                            ready.setPendingAudit(event(ready, actor.username(), "CREATE_APPLICATION_CARD", List.of(
                                new AuditEvent.Change("item", null, Integer.toString(planned.number())),
                                new AuditEvent.Change("cardId", null, card.cardId()))));
                            return operations.write(client.update(ready)).flatMap(submissions::finishAudit);
                        });
                })))).block();
        }
        if (started) {
            operations.run(() -> client.get(CardApplication.class, id)
                .flatMap(this::finishPending).flatMap(this::completeIfFinished)).block();
        }
    }

    private Mono<CardApplication> pause(String id, Throwable failure) {
        return operations.run(() -> client.get(CardApplication.class, id).flatMap(value -> {
            if (value.getState() == CardApplication.State.COMPLETED) { return Mono.just(value); }
            String reason = failure instanceof ResponseStatusException response ? response.getReason()
                : "建卡结果待核对，请检查已保存逐卡结果后继续";
            value.setFulfilment(value.getFulfilment().status(ApplicationFulfilment.State.PAUSED, session, reason));
            if (value.getPendingAudit() == null) {
                value.setPendingAudit(event(value, value.getFulfilment().runner(), "PAUSE_APPLICATION_BUILD",
                    List.of(new AuditEvent.Change("reason", null, reason))));
            }
            return operations.write(client.update(value));
        }));
    }

    private Mono<CardApplication> finishPending(CardApplication value) {
        return submissions.finishAudit(value).flatMap(ready -> {
            var end = ready.getPendingEnd();
            if (end == null) { return Mono.just(ready); }
            if (result(ready, end.number()) != null) { throw conflict("结束待办与已有结果冲突，请核对"); }
            return actualCards(ready).filter(card -> card.getApplicationSource().item() == end.number())
                .hasElements().flatMap(exists -> {
                    if (exists) { return Mono.error(conflict("结束待办已有实体卡，不能释放该项预占")); }
                    var results = new ArrayList<>(ready.getItemResults());
                    results.add(new ApplicationFulfilment.Result(end.number(), ApplicationFulfilment.ItemState.ENDED,
                        null, end.reason(), end.actor(), end.at()));
                    ready.setItemResults(results);
                    ready.setPendingEnd(null);
                    return operations.write(client.update(ready));
                });
        });
    }

    private Mono<CardApplication> completeIfFinished(CardApplication value) {
        if (value.getFulfilment() == null || value.getState() == CardApplication.State.COMPLETED
            || value.getAllocations().stream().anyMatch(item -> result(value, item.number()) == null)) {
            return Mono.just(value);
        }
        value.setState(CardApplication.State.COMPLETED);
        value.setFulfilment(value.getFulfilment().status(ApplicationFulfilment.State.COMPLETED, session, null));
        value.setPendingAudit(event(value, value.getFulfilment().runner(), "COMPLETE_APPLICATION_BUILD", List.of(
            new AuditEvent.Change("state", CardApplication.State.APPROVED.name(), CardApplication.State.COMPLETED.name()))));
        return operations.write(client.update(value)).flatMap(submissions::finishAudit);
    }

    private Mono<CardApplication> confirmReady(Actor actor, CardApplication value,
        ApplicationFulfilmentPlanning.Saved saved, Map<String, Long> versions) {
        var run = value.getFulfilment();
        Mono<Actor> runner = run == null ? Mono.just(actor) : runner(value);
        return runner.flatMap(original -> identity(original).flatMap(identity ->
            adoptDesigns(value, saved, versions).flatMap(adopted -> {
                if (firstQslPlan(value)) {
                    value.setAllocations(ApplicationFulfilmentPlanning.regroup(saved, adopted.capacities()));
                }
                value.setFulfilment(run == null
                    ? new ApplicationFulfilment.Run(original.username(), identity, Instant.now(), adopted.designs(),
                        ApplicationFulfilment.State.RUNNING, session, null)
                    : run.resume(adopted.designs(), session));
                value.setPendingAudit(event(value, actor.username(), run == null
                    ? "START_APPLICATION_BUILD" : "CONTINUE_APPLICATION_BUILD", List.of(
                        new AuditEvent.Change("runner", run == null ? null : run.runner(), original.username()))));
                // The first execution and its revised reservation plan become visible in one Extension write.
                return operations.write(client.update(value)).flatMap(submissions::finishAudit);
            })));
    }

    private record AdoptedDesigns(List<ApplicationFulfilment.Design> designs, Map<String, Long> capacities) { }

    private Mono<AdoptedDesigns> adoptDesigns(CardApplication value,
        ApplicationFulfilmentPlanning.Saved saved, Map<String, Long> versions) {
        var ids = saved.uncreatedDesignIds();
        if (versions == null || !versions.keySet().equals(ids)) {
            throw conflict("请核对全部尚未创建项的当前卡款");
        }
        // Already saved cards only need their original receipt recovered, even if their design is now retired.
        var adopted = new LinkedHashMap<String, ApplicationFulfilment.Design>();
        var capacities = new LinkedHashMap<String, Long>();
        if (value.getFulfilment() != null) {
            value.getFulfilment().designs().forEach(design -> adopted.put(design.cardDesignId(), design));
        }
        return Flux.fromIterable(ids).concatMap(id -> client.fetch(CardDesign.class, id)
            .filter(design -> value.getSpec().callsignId().equals(design.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(conflict("预占卡款已不存在"))).doOnNext(design -> {
                if (!Objects.equals(versions.get(id), design.getMetadata().getVersion())
                    || design.getBusinessRevision() == null) { throw conflict("卡款已变化，请重新核对图片、容量和总量"); }
                var usage = value.getSpec().kind() == CardApplication.Kind.QSL
                    ? Card.Type.QSL : Card.Type.EYEBALL_ONLINE;
                if (!design.getSpec().isEnabled() || design.getSpec().isDeleted() || design.getPendingAudit() != null
                    || !design.getSpec().usages().allows(usage)) {
                    throw conflict("预占卡款当前不可办理，请先核对库存资料");
                }
                adopted.put(id, new ApplicationFulfilment.Design(id, design.getBusinessRevision()));
                capacities.put(id, design.getSpec().effectiveQsoCapacity());
            })).then(Mono.fromSupplier(() -> new AdoptedDesigns(List.copyOf(adopted.values()), Map.copyOf(capacities))));
    }

    /** Caller holds both the application/card gate and QsoOperations until the first plan is saved. */
    private Mono<Void> validateUncreatedSources(CardApplication value, ApplicationFulfilmentPlanning.Saved saved) {
        return Flux.fromIterable(saved.uncreated()).concatMap(item -> Flux.fromIterable(item.qsos()))
            .concatMap(hint -> client.fetch(Qso.class, hint.qsoId())
                .filter(qso -> value.getSpec().callsignId().equals(qso.getSpec().callsignId())
                    && !qso.getDeleted() && !qso.getCardSuppressed()
                    && qso.getPendingAudit() == null && qso.getPendingReference() == null
                    && hint.businessRevision() != null && hint.businessRevision().equals(qso.getBusinessRevision()))
                .switchIfEmpty(Mono.error(conflict("尚未建卡项的通联来源已变化或存在待办，请核对后继续")))
                .flatMap(qso -> client.listAll(Card.class, ListOptions.builder()
                    .andQuery(equal("spec.callsignId", value.getSpec().callsignId()))
                    .andQuery(equal("spec.currentQsoIds", hint.qsoId())).build(), Sort.unsorted()).hasElements()
                    .flatMap(occupied -> occupied
                        ? Mono.error(conflict("尚未建卡项的通联已有有效卡片，请核对后继续")) : Mono.just(qso))))
            .then();
    }

    private static boolean firstQslPlan(CardApplication value) {
        return value.getSpec().kind() == CardApplication.Kind.QSL && value.getState() == CardApplication.State.APPROVED
            && value.getFulfilment() == null;
    }

    private Mono<Actor> runner(CardApplication value) {
        var run = value.getFulfilment();
        if (run == null) { return Mono.error(conflict("未保存原执行人，不能继续")); }
        return access.actorFor(run.runner()).switchIfEmpty(Mono.error(conflict("原执行账号已不存在")))
            .flatMap(actor -> identity(actor).filter(identity -> identity.equals(run.runnerIdentity()))
                .switchIfEmpty(Mono.error(conflict("原执行账号身份已变化，不能由同名新账号接管")))
                .then(callsigns.requireOperation(actor, value.getSpec().callsignId(), PermissionNode.P03)).thenReturn(actor));
    }

    private Mono<Instant> identity(Actor actor) {
        return client.fetch(User.class, actor.username()).filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getSpec() != null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(user -> user.getMetadata().getCreationTimestamp())
            .switchIfEmpty(Mono.error(conflict("执行账号不存在或已停用")));
    }

    private Mono<CardApplication> writable(Actor actor, String scope, String id) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03)
            .then(Mono.defer(() -> client.fetch(CardApplication.class, InputText.required(id, "申请编号", 128))))
            .filter(value -> scope.equals(value.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此申请")));
    }

    private Mono<View> view(Actor actor, CardApplication value) {
        var run = value.getFulfilment();
        var state = run == null ? null : run.state();
        String reason = run == null ? null : run.reason();
        if (state == ApplicationFulfilment.State.RUNNING && (!session.equals(run.session())
            || !jobs.contains(value.getMetadata().getName()))) {
            state = ApplicationFulfilment.State.PAUSED;
            reason = "进程中断，请检查逐卡结果并手动继续";
        }
        var displayedState = state;
        String displayedReason = reason;
        return actualCards(value).collectList().flatMap(cards -> {
            var saved = ApplicationFulfilmentPlanning.inspect(value, cards);
            return Flux.fromIterable(saved.uncreatedDesignIds())
                .concatMap(id -> stock.getDesign(actor, value.getSpec().callsignId(), id)).collectList().map(designs -> {
                    var allocations = firstQslPlan(value) ? ApplicationFulfilmentPlanning.regroup(saved,
                        designs.stream().collect(Collectors.toMap(StockModels.DesignView::cardDesignId,
                            StockModels.DesignView::qsoCapacity))) : saved.allocations();
                    var reservation = firstQslPlan(value) ? new ReservationPlan(saved.uncreated().size(),
                        allocations.size() - saved.createdItems().size() - saved.endedItems().size()) : null;
                    return new View(ApplicationReadModels.Summary.from(value), run == null ? null : run.runner(),
                        run == null ? null : run.startedAt(), displayedState, displayedReason, value.getPendingEnd() != null,
                        !saved.createdItems().isEmpty(), reservation,
                        allocations.stream().map(item -> new Item(item, result(value, item.number()))).toList(), designs);
                });
        });
    }

    private Flux<Card> actualCards(CardApplication value) {
        return client.listAll(Card.class, ListOptions.builder().andQuery(equal("spec.callsignId", value.getSpec().callsignId()))
            .andQuery(equal("applicationId", value.getMetadata().getName())).build(), Sort.unsorted());
    }

    private static ApplicationAllocation allocation(CardApplication value, int number) {
        return value.getAllocations().stream().filter(item -> item.number() == number)
            .findFirst().orElseThrow(() -> InputText.invalid("不存在此计划卡片"));
    }

    private static ApplicationFulfilment.Result result(CardApplication value, int number) {
        return value.getItemResults().stream().filter(item -> item.number() == number).findFirst().orElse(null);
    }

    private static void requireApproved(CardApplication value) {
        if (value.getState() != CardApplication.State.APPROVED || value.getPreparationPending() || value.getPendingAudit() != null) {
            throw conflict(value.getState() == CardApplication.State.REJECTED && value.currentDecision() != null
                ? value.currentDecision().reason() : "仅审核通过且无待完成操作的申请可以建卡");
        }
    }

    private static AuditEvent event(CardApplication value, String actor, String action, List<AuditEvent.Change> changes) {
        return new AuditEvent(value.getMetadata().getName() + ":" + action + ":" + UUID.randomUUID(), Instant.now(),
            actor, value.getSpec().callsignId(), "CardApplication", value.getMetadata().getName(), action, changes);
    }
}
