package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoProbeSupport;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Opt-in checks against Halo storage/indexes; never included in the ordinary plugin JAR. */
@Component
public class M1ParcelProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M1ParcelProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                 CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslparcelprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "寄送平台探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class,
                        failure -> json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无寄送探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "平台探针仅允许超管执行和查看")));
    }

    private Report verify(Actor actor) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        String instanceId = instance(actor);
        check(checks, started, "concurrent-pack-real-unique-index", () -> concurrentPack(actor, instanceId));
        check(checks, started, "concurrent-confirm-real-cas", () -> concurrentConfirm(actor, instanceId));
        for (String action : List.of("CREATE", "DISPATCH", "CONFIRM_RECEIPT")) {
            for (boolean afterCommit : new boolean[] {false, true}) {
                check(checks, started, action + "-business-" + (afterCommit ? "after-commit" : "before-write"),
                    () -> failure(actor, instanceId, action, "business", afterCommit));
            }
            for (String phase : List.of("audit", "ack")) {
                check(checks, started, action + "-" + phase + "-before-write",
                    () -> failure(actor, instanceId, action, phase, false));
            }
        }
        check(checks, started, "blocked-instance-keeps-existing-card-receipt", () -> blocked(actor));
        check(checks, started, "restart-pending-dispatch-and-receipt", this::restartFixtures);
        lastReport = new Report(started, Instant.now(), true, List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, Instant started, String name,
                       Supplier<Map<String, Object>> operation) {
        try {
            checks.add(new Check(name, true, operation.get(), null));
        } catch (RuntimeException failure) {
            checks.add(new Check(name, false, Map.of(), failure.getClass().getName() + ": " + failure.getMessage()));
            lastReport = new Report(started, Instant.now(), false, List.copyOf(checks));
            throw new ProbeFailure(lastReport, failure);
        }
    }

    private Map<String, Object> concurrentPack(Actor actor, String instanceId) {
        var fixture = fixture(actor, instanceId);
        var gate = Sinks.<Void>one();
        var counts = new AtomicInteger();
        var target = proxy((method, args, result) -> {
            if (method.equals("countBy") && args[0] == Parcel.class) {
                return ((Mono<?>) result).flatMap(value -> {
                    ensure(value.equals(0L), "竞争开始前卡片已入包");
                    int arrived = counts.incrementAndGet();
                    if (arrived == 2) { gate.tryEmitEmpty(); }
                    return arrived <= 2 ? gate.asMono().thenReturn(value) : Mono.just(value);
                });
            }
            return result;
        });
        // Separate queues deliberately race after both have observed zero membership.
        var first = parcels(target);
        var second = parcels(target);
        var signals = await(Mono.zip(first.create(actor, instanceId, fixture.command()).materialize(),
            second.create(actor, instanceId, command(fixture.card())).materialize()));
        requireSingleConflict(List.of(signals.getT1(), signals.getT2()));
        ensure(count(fixture.card().cardId()) == 1, "真实唯一索引未保留一条卡片包裹关系");
        var delivery = await(parcels(client).forCard(actor, instanceId, fixture.card().cardId()));
        ensure(delivery.parcel() != null && !delivery.parcel().auditPending(), "成功入包未完成审计");
        unchanged(actor, fixture);
        return Map.of("callsignId", instanceId, "cardId", fixture.card().cardId(),
            "parcelId", delivery.parcel().parcelId(), "bothObservedZero", counts.get() == 2,
            "successes", 1, "conflicts", 1, "currentAssociations", 1, "dependenciesUnchanged", true);
    }

    private Map<String, Object> concurrentConfirm(Actor actor, String instanceId) {
        var fixture = fixture(actor, instanceId);
        var sent = sent(actor, fixture);
        var credentials = credentials(sent.parcelId());
        var gate = Sinks.<Void>one();
        var fetches = new AtomicInteger();
        var target = proxy((method, args, result) -> {
            if (method.equals("fetch") && args[0] == Parcel.class && args[1].equals(sent.parcelId())) {
                return ((Mono<?>) result).flatMap(value -> {
                    int arrived = fetches.incrementAndGet();
                    if (arrived == 2) { gate.tryEmitEmpty(); }
                    return arrived <= 2 ? gate.asMono().thenReturn(value) : Mono.just(value);
                });
            }
            return result;
        });
        var first = parcels(target);
        var second = parcels(target);
        var signals = await(Mono.zip(first.confirm(credentials).materialize(), second.confirm(credentials).materialize()));
        requireSingleConflict(List.of(signals.getT1(), signals.getT2()));
        var current = await(client.get(Parcel.class, sent.parcelId()));
        var receipt = current.getSpec().groups().getFirst().receipt();
        ensure(receipt != null && current.getPendingAudit() == null, "确认竞争未留下完整收件事实");
        ensure(await(second.confirm(credentials)).confirmedAt().equals(receipt.at()), "重复确认刷新了原时间");
        long eventCount = events(sent.parcelId(), receipt.at()).stream()
            .filter(event -> event.action().equals("CONFIRM_RECEIPT")).count();
        ensure(eventCount == 1, "竞争确认生成重复事件");
        unchanged(actor, fixture);
        return Map.of("callsignId", instanceId, "parcelId", sent.parcelId(), "successes", 1,
            "conflicts", 1, "receiptAt", receipt.at().toString(), "receiptEvents", eventCount,
            "retryPreservedReceipt", true, "dependenciesUnchanged", true);
    }

    private Map<String, Object> failure(Actor actor, String instanceId, String action,
                                        String phase, boolean afterCommit) {
        var fixture = fixture(actor, instanceId);
        ParcelModels.ParcelView prepared = null;
        if (!action.equals("CREATE")) {
            prepared = await(parcels(client).create(actor, instanceId, fixture.command()));
            if (action.equals("CONFIRM_RECEIPT")) {
                prepared = await(parcels(client).dispatch(actor, instanceId, prepared.parcelId(), dispatch(prepared)));
            }
        }
        String id = prepared == null ? RequestIdentity.name("parcel", instanceId + ":" + actor.username(),
            fixture.command().requestId()) : prepared.parcelId();
        var state = prepared;
        var credentials = action.equals("CONFIRM_RECEIPT") ? credentials(id) : null;
        Predicate<Object> match = value -> phase.equals("audit")
            ? value instanceof DailyAudit day && day.getSpec().entries().stream()
                .anyMatch(event -> event.objectId().equals(id) && event.action().equals(action))
            : value instanceof Parcel parcel && parcel.getMetadata().getName().equals(id)
                && (phase.equals("business") ? parcel.getPendingAudit() != null : parcel.getPendingAudit() == null);
        var broken = parcels(failing(match, afterCommit));
        expectStatus(503, () -> action(broken, actor, fixture, state, credentials, action));
        var stored = await(client.fetch(Parcel.class, id));
        boolean committed = !phase.equals("business") || afterCommit;
        ensure(saved(stored, action) == committed, "注入失败后的业务事实与实际提交阶段不符");
        AuditEvent pending = stored == null ? null : stored.getPendingAudit();
        ensure((pending != null) == committed, "注入失败后的持久待补状态不符");
        if (!phase.equals("audit")) {
            expectStatus(503, () -> await(broken.list(actor, instanceId, 1, 20)));
        } else {
            ensure(await(broken.pending(actor, instanceId, 1, 100)).items().stream()
                .anyMatch(parcel -> parcel.parcelId().equals(id)), "待补包裹不可发现");
        }
        // Faults have a known injection boundary. A fresh queue is safe here; separate samples
        // below remain persisted until a real restart and are not recovered by this probe.
        var resumed = parcels(client);
        if (committed) { await(resumed.retryAudit(actor, instanceId, id)); }
        else { action(resumed, actor, fixture, state, credentials, action); }
        await(resumed.retryAudit(actor, instanceId, id));
        var current = await(client.get(Parcel.class, id));
        ensure(current.getPendingAudit() == null && saved(current, action), "失败恢复未完成原操作及审计");
        if (committed) { ensure(current.getSpec().equals(stored.getSpec()), "补记改变原包裹事实或时间"); }
        Instant occurred = action.equals("CREATE") ? current.getSpec().createdAt()
            : action.equals("DISPATCH") ? current.getSpec().dispatch().at()
            : current.getSpec().groups().getFirst().receipt().at();
        var matched = events(id, occurred).stream().filter(event -> event.action().equals(action)).toList();
        ensure(matched.size() == 1 && (pending == null || matched.getFirst().withRecordedAt(null).equals(pending.withRecordedAt(null))),
            "重试丢失、替换或重复原操作审计事件");
        unchanged(actor, fixture);
        return Map.of("callsignId", instanceId, "parcelId", id, "action", action, "phase", phase,
            "afterCommit", afterCommit, "businessSavedBeforeRecovery", committed,
            "eventId", matched.getFirst().id(), "occurredAt", occurred.toString(),
            "eventCountAfterTwoRetries", 1, "dependenciesUnchanged", true);
    }

    private Map<String, Object> blocked(Actor actor) {
        String instanceId = instance(actor);
        var fixture = fixture(actor, instanceId);
        var sent = sent(actor, fixture);
        var credentials = credentials(sent.parcelId());
        var service = parcels(client);
        await(service.publicView(credentials));
        var instance = await(client.get(CallsignInstance.class, instanceId));
        var original = instance.getSpec();
        instance.setSpec(new CallsignInstance.Spec(original.callsign(), original.ownerUsername(),
            original.defaultActivityId(), original.ready(), true, original.createdBy(), original.createdAt(),
            actor.username(), Instant.now(), original.ownerAccountCreatedAt(), original.grantGeneration()));
        await(client.update(instance));
        try {
            ensure(await(service.publicView(credentials)).confirmedAt() == null, "封锁不能阻断已有卡片的公开查看，也不能被动确认");
            ensure(await(service.confirm(credentials)).confirmedAt() != null, "封锁后已有卡片仍应允许主动确认");
        } finally {
            var current = await(client.get(CallsignInstance.class, instanceId));
            current.setSpec(original);
            await(client.update(current));
        }
        ensure(await(service.publicView(credentials)).confirmedAt() != null, "解除封锁不能清空已有确认");
        ensure(await(service.confirm(credentials)).confirmedAt() != null, "解除封锁后原链接不能主动确认");
        unchanged(actor, fixture);
        return Map.of("callsignId", instanceId, "parcelId", sent.parcelId(),
            "blockedGetStatus", 200, "blockedConfirmStatus", 200, "originalTokenWorksAfterUnblock", true);
    }

    private Map<String, Object> restartFixtures() {
        var owner = new Actor("m701-probe-owner", false, true, true);
        String instanceId = instance(owner);
        var dispatchFixture = fixture(owner, instanceId);
        var parcel = await(parcels(client).create(owner, instanceId, dispatchFixture.command()));
        var pendingDispatch = parcels(failing(value -> hasEvent(value, parcel.parcelId(), "DISPATCH"), false));
        expectStatus(503, () -> await(pendingDispatch.dispatch(owner, instanceId, parcel.parcelId(), dispatch(parcel))));
        var receiptFixture = fixture(owner, instanceId);
        var sent = sent(owner, receiptFixture);
        var credentials = credentials(sent.parcelId());
        var pendingReceipt = parcels(failing(value -> hasEvent(value, sent.parcelId(), "CONFIRM_RECEIPT"), false));
        expectStatus(503, () -> await(pendingReceipt.confirm(credentials)));
        unchanged(owner, dispatchFixture);
        unchanged(owner, receiptFixture);
        return Map.of("pendingLeftForActualRestart", true, "ownerUsername", owner.username(),
            "callsignId", instanceId,
            "dispatch", pendingEvidence(await(client.get(Parcel.class, parcel.parcelId()))),
            "receipt", pendingEvidence(await(client.get(Parcel.class, sent.parcelId()))));
    }

    private static Map<String, Object> pendingEvidence(Parcel parcel) {
        var event = parcel.getPendingAudit();
        var group = parcel.getSpec().groups().getFirst();
        var evidence = new LinkedHashMap<String, Object>(Map.of("parcelId", parcel.getMetadata().getName(), "groupId", group.groupId(),
            "cardId", group.cardIds().getFirst(), "eventId", event.id(), "action", event.action(),
            "actor", event.actor(), "occurredAt", event.occurredAt().toString(),
            "eventDate", AuditWriter.dayOf(event.occurredAt()).toString(),
            "dispatchAt", parcel.getSpec().dispatch().at().toString()));
        if (group.receipt() != null) { evidence.put("receiptAt", group.receipt().at().toString()); }
        return Map.copyOf(evidence);
    }

    private static boolean hasEvent(Object value, String id, String action) {
        return value instanceof DailyAudit day && day.getSpec().entries().stream()
            .anyMatch(event -> event.objectId().equals(id) && event.action().equals(action));
    }

    private static boolean saved(Parcel parcel, String action) {
        return parcel != null && (action.equals("CREATE") || action.equals("DISPATCH")
            && parcel.getSpec().dispatch() != null || action.equals("CONFIRM_RECEIPT")
            && parcel.getSpec().groups().getFirst().receipt() != null);
    }

    private void unchanged(Actor actor, Fixture fixture) {
        var card = await(client.get(Card.class, fixture.card().cardId()));
        ensure(card.getMetadata().getVersion().equals(fixture.card().version())
            && card.getSpec().equals(fixture.cardState().getSpec())
            && Objects.equals(card.getProduction(), fixture.cardState().getProduction()), "寄送写入改变了卡片");
        var qso = await(client.get(Qso.class, fixture.qso().getMetadata().getName()));
        ensure(qso.getMetadata().getVersion().equals(fixture.qso().getMetadata().getVersion())
            && qso.getSpec().equals(fixture.qso().getSpec()), "寄送写入回写了 QSO");
        ensure(await(stock(client).summaries(actor, fixture.callsignId(), List.of(fixture.inventory().cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst()))
            .equals(fixture.inventory()), "寄送写入改变了库存");
    }

    private Fixture fixture(Actor actor, String instanceId) {
        var qsoOperations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        qsoOperations.indexesReady();
        var qsoService = new QsoService(client, callsigns, new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), qsoOperations,
            QsoProbeSupport.createReferences(client, access),
            com.bi1kbu.qsl.qso.QsoProbeSupport.createActivities(client, callsigns));
        var qso = await(qsoService.create(actor, instanceId, new ApiModels.CreateQso(key(), "2026-10-20", "00:00",
            "TEST-M104/P", "BG4ABC/P", "SSB", "20m", "14.25", "北京", null, null, "测试原卡通信地址", null,
            null, null, null, null, null, null, null, null, null, null)));
        var stock = stock(client);
        var design = await(stock.createDesign(actor, instanceId, new StockModels.CreateDesign(key(), "寄送测试卡款", null, new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, 1L, 18L)));

        var cards = cards(client);
        var created = await(cards.create(actor, instanceId, new CardModels.CreateCard(key(), design.cardDesignId(), List.of(qso.qsoId()))));
        var made = await(cards.complete(actor, instanceId, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)));
        return new Fixture(instanceId, made, command(made), await(client.get(Card.class, made.cardId())),
            await(client.get(Qso.class, qso.qsoId())), await(stock.summaries(actor, instanceId, List.of(design.cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst())));
    }

    private static ParcelModels.CreateParcel command(CardModels.CardView card) {
        return new ParcelModels.CreateParcel(key(), card.cardId(), card.version(), "BG4ABC", "寄送测试接收人",
            null, "本次独立寄送地址", null, null, null, null);
    }

    private ParcelModels.ParcelView sent(Actor actor, Fixture fixture) {
        var service = parcels(client);
        var parcel = await(service.create(actor, fixture.callsignId(), fixture.command()));
        return await(service.dispatch(actor, fixture.callsignId(), parcel.parcelId(), dispatch(parcel)));
    }

    private static ParcelModels.DispatchParcel dispatch(ParcelModels.ParcelView parcel) {
        return new ParcelModels.DispatchParcel(parcel.version(), "测试挂号信", "M104-PROBE");
    }

    private ParcelModels.PublicAccess credentials(String parcelId) {
        var group = await(client.get(Parcel.class, parcelId)).getSpec().groups().getFirst();
        return new ParcelModels.PublicAccess(parcelId, group.groupId(), group.token(), "ALL_RECEIVED");
    }

    private static void action(ParcelService service, Actor actor, Fixture fixture,
                               ParcelModels.ParcelView prepared, ParcelModels.PublicAccess credentials, String action) {
        switch (action) {
            case "CREATE" -> await(service.create(actor, fixture.callsignId(), fixture.command()));
            case "DISPATCH" -> await(service.dispatch(actor, fixture.callsignId(), prepared.parcelId(), dispatch(prepared)));
            case "CONFIRM_RECEIPT" -> await(service.confirm(credentials));
            default -> throw new IllegalArgumentException("Unsupported probe action");
        }
    }

    private String instance(Actor actor) {
        return await(callsigns.create(actor, new ApiModels.CreateInstance(key(), "TEST-M104"))).callsignId();
    }

    private ParcelService parcels(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new ParcelService(target, callsigns, operations, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new CardPacking(target), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    }

    private StockService stock(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new StockService(target, callsigns, operations, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new CardImageService(target), new com.bi1kbu.qsl.application.ApplicationReservations(target));
    }

    private CardService cards(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var audit = new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var images = new CardImageService(target);
        return new CardService(target, callsigns, new StockService(target, callsigns, operations, audit, images, new com.bi1kbu.qsl.application.ApplicationReservations(target)),
            operations, audit, images, com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
    }

    private ReactiveExtensionClient failing(Predicate<Object> match, boolean afterCommit) {
        var fail = new AtomicBoolean(true);
        return proxy((method, args, result) -> {
            if ((method.equals("create") || method.equals("update")) && match.test(args[0]) && fail.getAndSet(false)) {
                var error = Mono.error(new IllegalStateException("M1 parcel injected "
                    + (afterCommit ? "after commit" : "before write")));
                return afterCommit ? ((Mono<?>) result).then(error) : error;
            }
            return result;
        });
    }

    private ReactiveExtensionClient proxy(Intercept intercept) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try { return intercept.apply(method.getName(), args, method.invoke(client, args)); }
                catch (InvocationTargetException error) { throw error.getCause(); }
            });
    }

    private long count(String cardId) {
        return await(client.countBy(Parcel.class, ListOptions.builder()
            .andQuery(equal("spec.currentCardIds", cardId)).build()));
    }

    private List<AuditEvent> events(String id, Instant time) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(time))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(id)).toList()));
    }

    private static void requireSingleConflict(List<? extends Signal<?>> signals) {
        ensure(signals.stream().filter(Signal::isOnNext).count() == 1, "实际并发操作须只有一次成功");
        var error = signals.stream().filter(Signal::isOnError).findFirst().orElseThrow().getThrowable();
        ensure(error instanceof ResponseStatusException status && status.getStatusCode().value() == 409,
            "实际并发操作未返回 409 冲突");
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) { throw new IllegalStateException(message); }
    }
    private static void expectStatus(int expected, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected,
                "预期 HTTP " + expected + "，实际 " + error.getStatusCode());
            return;
        }
        throw new IllegalStateException("预期 HTTP " + expected + " 未发生");
    }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static String key() { return UUID.randomUUID().toString(); }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }
    private interface Intercept { Object apply(String method, Object[] args, Object result); }
    private record Fixture(String callsignId, CardModels.CardView card, ParcelModels.CreateParcel command,
                           Card cardState, Qso qso, StockModels.DesignInventory inventory) { }
    public record Check(String name, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) { }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report, RuntimeException cause) { super(cause); this.report = report; }
    }
}
