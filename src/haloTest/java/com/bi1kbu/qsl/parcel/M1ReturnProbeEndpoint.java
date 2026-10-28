package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Actual Halo write/index failure checks, excluded from the ordinary plugin JAR. */
@Component
public class M1ReturnProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M1ReturnProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslreturnprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/prepare-ui", request -> administrator().flatMap(actor ->
                Mono.fromCallable(() -> {
                    var owner = new Actor("m0-owner-a", false, true, true);
                    String instanceId = instance(owner);
                    var fixture = fixture(owner, instanceId);
                    expectStatus(503, () -> await(parcels(failing(7, false))
                        .returnCard(owner, instanceId, fixture.parcelId(), fixture.command())));
                    return Map.of("callsignId", instanceId, "parcelId", fixture.parcelId(),
                        "cardId", fixture.card().cardId(), "batchId", fixture.batch().batchId(),
                        "qsoId", fixture.qso().getMetadata().getName());
                }).subscribeOn(Schedulers.boundedElastic()).cache()
                    .flatMap(value -> json(HttpStatus.CREATED, value))))
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "退回探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class,
                        error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无退回探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "平台探针仅允许超管")));
    }

    private Report verify(Actor administrator) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        var owner = new Actor("m0-owner-a", false, true, true);
        String instanceId = instance(owner);
        for (int step = 1; step <= 8; step++) {
            final int position = step;
            for (boolean afterCommit : new boolean[] {false, true}) {
                check(checks, started, "return-step-" + step + (afterCommit ? "-after-commit" : "-before-write"),
                    () -> failure(owner, administrator, instanceId, position, afterCommit));
            }
        }
        check(checks, started, "return-versus-dispatch-real-version", () -> competing(owner, instanceId));
        check(checks, started, "restart-pending-return", () -> restartFixtures(owner, instanceId));
        lastReport = new Report(started, Instant.now(), true, List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, Instant started, String name,
                       Supplier<Map<String, Object>> action) {
        try {
            checks.add(new Check(name, true, action.get(), null));
        } catch (RuntimeException error) {
            checks.add(new Check(name, false, Map.of(), error.getClass().getName() + ": " + error.getMessage()));
            lastReport = new Report(started, Instant.now(), false, List.copyOf(checks));
            throw new ProbeFailure(lastReport, error);
        }
    }

    private Map<String, Object> failure(Actor owner, Actor administrator, String instanceId,
                                        int step, boolean afterCommit) {
        var fixture = fixture(owner, instanceId);
        var broken = parcels(failing(step, afterCommit));
        expectStatus(503, () -> await(broken.returnCard(owner, instanceId, fixture.parcelId(), fixture.command())));
        var stored = await(client.get(Parcel.class, fixture.parcelId()));
        var task = stored.getReturnTask();
        ensure((task != null) == (step > 1 || afterCommit), "退回意图的实际持久状态不符");
        if (task != null && !task.completed()) {
            locked(owner, fixture);
        }
        // These faults have a known injection boundary. Fresh queues emulate rebuilt indexes;
        // separate untouched fixtures below must survive an actual process restart.
        var recovered = parcels(client);
        var finished = task == null
            ? await(recovered.returnCard(owner, instanceId, fixture.parcelId(), fixture.command()))
            : await(recovered.resumeReturn(administrator, instanceId, fixture.parcelId()));
        ensure(finished.terminated() && finished.returnTask().completed() && !finished.auditPending(),
            "恢复后未完成退空与审计");
        if (task != null) {
            ensure(finished.returnTask().actor().equals(task.actor()) && finished.returnTask().at().equals(task.at()),
                "恢复人或恢复时间覆盖了原退回事实");
        }
        ensure(await(recovered.returnCard(administrator, instanceId, fixture.parcelId(), fixture.command()))
            .equals(finished), "同一退回重放改变结果");
        ensure(await(recovered.resumeReturn(owner, instanceId, fixture.parcelId())).equals(finished),
            "重复继续改变结果");
        verifyFinished(owner, fixture, finished);
        return Map.of("callsignId", instanceId, "parcelId", fixture.parcelId(), "cardId", fixture.card().cardId(),
            "step", step, "afterCommit", afterCommit, "intentSaved", task != null,
            "originalActorAndTimePreserved", true, "cardEvents", 1, "parcelEvents", 1);
    }

    private void locked(Actor owner, Fixture fixture) {
        var actions = await(cards(client).actions(owner, fixture.callsignId(), fixture.card().cardId()));
        ensure(actions.returnPending() && actions.allowed().equals(java.util.Set.of("RESUME_RETURN")),
            "待退回卡片仍可办理其他动作");
        var parcel = await(client.get(Parcel.class, fixture.parcelId()));
        ensure(await(client.countBy(Parcel.class, ListOptions.builder()
            .andQuery(equal("relatedCardIds", fixture.card().cardId())).build())) == 1,
            "移出成员后的持久退回锁不可查询");
        expectStatus(409, () -> await(parcels(client).dispatch(owner, fixture.callsignId(), fixture.parcelId(),
            new ParcelModels.DispatchParcel(parcel.getMetadata().getVersion(), "测试邮寄", null))));
        var card = await(cards(client).status(owner, fixture.callsignId(), fixture.card().cardId()));
        expectStatus(409, () -> await(cards(client).softDelete(owner, fixture.callsignId(), card.cardId(),
            new CardModels.ChangeCard(card.version()))));
        expectStatus(409, () -> await(cards(client).release(owner, fixture.callsignId(), card.cardId(),
            new CardModels.ChangeCard(card.version()))));
    }

    private void verifyFinished(Actor owner, Fixture fixture, ParcelModels.ParcelView finished) {
        var stored = await(client.get(Card.class, fixture.card().cardId()));
        ensure(stored.getSpec().stage() == Card.Stage.REWORK && stored.getPendingAudit() == null,
            "卡片没有进入可重新制卡阶段");
        ensure(stored.getSpec().qsoSnapshots().equals(fixture.rawCard().getSpec().qsoSnapshots())
            && stored.getSpec().currentQsoIds().equals(fixture.rawCard().getSpec().currentQsoIds())
            && Objects.equals(stored.getProduction(), fixture.rawCard().getProduction())
            && Objects.equals(stored.getImage(), fixture.rawCard().getImage()), "退回改变快照、来源、图片或制作历史");
        var qso = await(client.get(Qso.class, fixture.qso().getMetadata().getName()));
        ensure(qso.getSpec().equals(fixture.qso().getSpec())
            && qso.getMetadata().getVersion().equals(fixture.qso().getMetadata().getVersion()), "退回改写QSO");
        ensure(await(stock(client).getBatch(owner, fixture.callsignId(), fixture.batch().batchId()))
            .equals(fixture.batch()), "退回改变库存或批次");
        ensure(await(client.countBy(Parcel.class, ListOptions.builder()
            .andQuery(equal("spec.currentCardIds", fixture.card().cardId())).build())) == 0, "当前包裹关系未清除");
        ensure(await(client.countBy(Parcel.class, ListOptions.builder()
            .andQuery(equal("relatedCardIds", fixture.card().cardId())).build())) == 0, "完成后退回锁未解除");
        var task = finished.returnTask();
        for (String id : List.of(fixture.parcelId(), fixture.card().cardId())) {
            var matched = events(id, task.at()).stream().filter(event ->
                event.action().equals(id.equals(fixture.parcelId()) ? "RETURN_CARD" : "RETURN_TO_PRODUCTION")).toList();
            ensure(matched.size() == 1 && matched.getFirst().actor().equals(task.actor())
                && matched.getFirst().occurredAt().equals(task.at()), "原事件丢失、重复或恢复者替代执行者");
        }
    }

    private Map<String, Object> competing(Actor owner, String instanceId) {
        var fixture = fixture(owner, instanceId);
        var gate = Sinks.<Void>one();
        var fetched = new AtomicInteger();
        var target = proxy((name, args, result) -> {
            if (name.equals("fetch") && args[0] == Parcel.class && args[1].equals(fixture.parcelId())) {
                return ((Mono<?>) result).flatMap(value -> {
                    int position = fetched.incrementAndGet();
                    if (position == 2) { gate.tryEmitEmpty(); }
                    return position <= 2 ? gate.asMono().thenReturn(value) : Mono.just(value);
                });
            }
            return result;
        });
        var signals = await(Mono.zip(
            parcels(target).returnCard(owner, instanceId, fixture.parcelId(), fixture.command()).materialize(),
            parcels(target).dispatch(owner, instanceId, fixture.parcelId(),
                new ParcelModels.DispatchParcel(fixture.command().version(), "竞争测试", null)).materialize()));
        var values = List.of(signals.getT1(), signals.getT2());
        ensure(values.stream().filter(value -> value.isOnNext()).count() == 1, "并发退回和投递必须仅一个成功");
        var error = values.stream().filter(value -> value.isOnError()).findFirst().orElseThrow().getThrowable();
        ensure(error instanceof ResponseStatusException status && status.getStatusCode().value() == 409,
            "并发落败请求未返回版本冲突");
        var parcel = await(client.get(Parcel.class, fixture.parcelId()));
        ensure((parcel.getSpec().dispatch() != null) != parcel.getSpec().terminated(), "投递和退空同时生效");
        return Map.of("callsignId", instanceId, "parcelId", fixture.parcelId(),
            "successes", 1, "conflicts", 1, "dispatched", parcel.getSpec().dispatch() != null);
    }

    private Map<String, Object> restartFixtures(Actor owner, String instanceId) {
        var samples = new ArrayList<Map<String, Object>>();
        for (int step : List.of(2, 7)) {
            var fixture = fixture(owner, instanceId);
            expectStatus(503, () -> await(parcels(failing(step, false))
                .returnCard(owner, instanceId, fixture.parcelId(), fixture.command())));
            locked(owner, fixture);
            var task = await(client.get(Parcel.class, fixture.parcelId())).getReturnTask();
            samples.add(Map.of("parcelId", fixture.parcelId(), "cardId", fixture.card().cardId(),
                "batchId", fixture.batch().batchId(), "qsoId", fixture.qso().getMetadata().getName(),
                "requestId", task.requestId(), "actor", task.actor(), "at", task.at().toString(),
                "failedStep", step, "occupied", fixture.batch().occupied()));
        }
        return Map.of("callsignId", instanceId, "ownerUsername", owner.username(),
            "pendingLeftForActualRestart", true, "samples", samples);
    }

    private Fixture fixture(Actor owner, String instanceId) {
        var qsoOperations = new QsoOperations();
        qsoOperations.indexesReady();
        var qsos = new QsoService(client, callsigns, new AuditWriter(client), qsoOperations,
            QsoProbeSupport.createReferences(client, access),
            com.bi1kbu.qsl.qso.QsoProbeSupport.createActivities(client, callsigns));
        var qso = await(qsos.create(owner, instanceId, new ApiModels.CreateQso(key(), "2026-10-20", "12:34",
            "TEST-M105/P", "BG4ABC/P", "SSB", "20m", null, "北京", null, null, "测试地址", null,
            null, null, null, null, null, null, null, null, null, null)));
        var stock = stock(client);
        var design = await(stock.createDesign(owner, instanceId, new StockModels.CreateDesign(key(), "退回探针卡款", null)));
        var batch = await(stock.createBatch(owner, instanceId,
            new StockModels.CreateBatch(key(), design.cardDesignId(), "退回探针批次", 20L, 18L)));
        var cards = cards(client);
        var created = await(cards.create(owner, instanceId,
            new CardModels.CreateCard(key(), batch.batchId(), List.of(qso.qsoId()))));
        var made = await(cards.complete(owner, instanceId, created.cardId(),
            new CardModels.CompleteCard(created.version(), Card.ProductionMethod.HANDWRITTEN)));
        var parcel = await(parcels(client).create(owner, instanceId,
            new ParcelModels.CreateParcel(key(), made.cardId(), made.version(), "BG4ABC",
                "测试接收人", "测试通信地址", null, null, null, null)));
        return new Fixture(instanceId, made, parcel.parcelId(),
            new ParcelModels.ReturnCard(key(), parcel.version(), made.cardId(), made.version()),
            await(client.get(Card.class, made.cardId())), await(client.get(Qso.class, qso.qsoId())),
            await(stock.getBatch(owner, instanceId, batch.batchId())));
    }

    private String instance(Actor owner) {
        return await(callsigns.create(owner, new ApiModels.CreateInstance(key(), "TEST-M105-PROBE"))).callsignId();
    }

    private ParcelService parcels(ReactiveExtensionClient target) {
        var operations = new CardOperations();
        operations.indexesReady();
        return new ParcelService(target, callsigns, operations, new AuditWriter(target), new CardPacking(target));
    }
    private StockService stock(ReactiveExtensionClient target) {
        var operations = new CardOperations();
        operations.indexesReady();
        return new StockService(target, callsigns, operations, new AuditWriter(target), new CardImageService(target));
    }
    private CardService cards(ReactiveExtensionClient target) {
        var operations = new CardOperations();
        operations.indexesReady();
        var audit = new AuditWriter(target);
        var images = new CardImageService(target);
        return new CardService(target, callsigns, new StockService(target, callsigns, operations, audit, images),
            operations, audit, images, com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations());
    }
    private ReactiveExtensionClient failing(int step, boolean afterCommit) {
        var writes = new AtomicInteger();
        return proxy((name, args, result) -> {
            if ((name.equals("create") || name.equals("update"))
                && (args[0] instanceof Parcel || args[0] instanceof Card || args[0] instanceof DailyAudit)
                && writes.incrementAndGet() == step) {
                var error = Mono.error(new IllegalStateException("M105 injected write " + step));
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
    private List<AuditEvent> events(String id, Instant time) {
        return await(client.fetch(DailyAudit.class, AuditWriter.dayName(AuditWriter.dayOf(time)))
            .map(day -> day.getSpec().entries().stream().filter(event -> event.objectId().equals(id)).toList())
            .defaultIfEmpty(List.of()));
    }
    private static void ensure(boolean condition, String message) {
        if (!condition) { throw new IllegalStateException(message); }
    }
    private static void expectStatus(int expected, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "预期HTTP " + expected + "，实际" + error.getStatusCode());
            return;
        }
        throw new IllegalStateException("预期HTTP " + expected + "未发生");
    }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static String key() { return UUID.randomUUID().toString(); }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }
    private interface Intercept { Object apply(String method, Object[] args, Object result); }
    private record Fixture(String callsignId, CardModels.CardView card, String parcelId,
                           ParcelModels.ReturnCard command, Card rawCard, Qso qso, StockModels.BatchView batch) { }
    public record Check(String name, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) { }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report, RuntimeException cause) { super(cause); this.report = report; }
    }
}
