package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.dao.OptimisticLockingFailureException;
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
import run.halo.app.extension.ReactiveExtensionClient;

/** Real Halo production/CAS checks, excluded from the ordinary plugin JAR. */
@Component
public class M1ProductionProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M1ProductionProbeEndpoint(AccessControl access, ReactiveExtensionClient client, CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslproductionprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "制卡平台探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure -> json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无制卡探针结果"))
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
        for (boolean completion : new boolean[] {false, true}) {
            for (boolean afterCommit : new boolean[] {false, true}) {
                for (String phase : List.of("business", "audit", "ack")) {
                    check(checks, started, (completion ? "complete-" : "edit-") + phase
                        + (afterCommit ? "-after-commit" : "-before-write"),
                        () -> failure(actor, completion, phase, afterCommit));
                }
            }
        }
        check(checks, started, "concurrent-edits-real-cas", () -> concurrent(actor, false));
        check(checks, started, "edit-vs-complete-real-cas", () -> concurrent(actor, true));
        check(checks, started, "restart-pending-production-fixture", this::restartFixture);
        lastReport = new Report(started, Instant.now(), true, List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, Instant started, String name, Supplier<Map<String, Object>> operation) {
        try {
            checks.add(new Check(name, true, operation.get(), null));
        } catch (RuntimeException failure) {
            checks.add(new Check(name, false, Map.of(), failure.getClass().getName() + ": " + failure.getMessage()));
            lastReport = new Report(started, Instant.now(), false, List.copyOf(checks));
            throw new ProbeFailure(lastReport, failure);
        }
    }

    private Map<String, Object> failure(Actor actor, boolean completion, String phase, boolean afterCommit) {
        var fixture = fixture(actor, instance(actor));
        String id = fixture.card().cardId();
        String eventId = id + (completion ? ":complete:" : ":edit:") + fixture.card().version();
        Predicate<Object> match = value -> {
            if (phase.equals("audit")) {
                return value instanceof DailyAudit day
                    && day.getSpec().entries().stream().anyMatch(event -> event.id().equals(eventId));
            }
            return value instanceof Card card && card.getMetadata().getName().equals(id)
                && (phase.equals("business") ? card.getPendingAudit() != null : card.getPendingAudit() == null);
        };
        var broken = service(failing(match, afterCommit));
        expectStatus(503, () -> action(broken, actor, fixture, completion));
        var stored = await(client.get(Card.class, id));
        boolean committed = !phase.equals("business") || afterCommit;
        ensure((stored.getMetadata().getVersion() > fixture.card().version()) == committed,
            "业务提交结果与注入阶段不一致");
        AuditEvent pending = stored.getPendingAudit();
        ensure((pending != null) == (committed && !(phase.equals("ack") && afterCommit)), "持久待补状态不正确");
        if (!phase.equals("audit")) {
            expectStatus(503, () -> await(broken.list(actor, fixture.callsignId(), 1, 20)));
        } else {
            ensure(await(broken.pending(actor, fixture.callsignId(), 1, 20)).items().stream()
                .anyMatch(card -> card.cardId().equals(id)), "待补卡片不可发现");
        }
        // These injected failures finish before storage or after its completed commit. A fresh
        // queue is safe for this check; the separate retained fixture requires a real process restart.
        var resumed = service(client);
        if (!committed) {
            action(resumed, actor, fixture, completion);
        } else {
            await(resumed.retryAudit(actor, fixture.callsignId(), id));
        }
        await(resumed.retryAudit(actor, fixture.callsignId(), id));
        var current = await(client.get(Card.class, id));
        ensure(current.getPendingAudit() == null, "卡片补记未完成");
        if (committed) {
            ensure(current.getSpec().equals(stored.getSpec())
                && java.util.Objects.equals(current.getProduction(), stored.getProduction()), "补记改变了原业务事实");
        }
        var matched = events(id, current.getSpec().updatedAt()).stream().filter(event -> event.id().equals(eventId)).toList();
        ensure(matched.size() == 1 && (pending == null || matched.getFirst().withRecordedAt(null).equals(pending.withRecordedAt(null))), "补记丢失、重复或替换原事件");
        unchangedDependencies(actor, fixture);
        if (completion) {
            var replay = action(resumed, actor, fixture, true);
            ensure(replay.production().equals(current.getProduction())
                && replay.version().equals(current.getMetadata().getVersion()), "重复完成改写了制作事实");
        }
        return Map.of("callsignId", fixture.callsignId(), "objectId", id, "eventId", eventId,
            "phase", phase, "afterCommit", afterCommit, "businessSavedBeforeRecovery", committed,
            "eventCountAfterTwoRetries", matched.size(), "dependenciesUnchanged", true);
    }

    private Map<String, Object> concurrent(Actor actor, boolean completion) {
        var fixture = fixture(actor, instance(actor));
        var original = fixture.card();
        var stale = await(client.get(Card.class, original.cardId()));
        var gate = Sinks.<Void>one();
        var fetches = new AtomicInteger();
        var target = proxy((method, args, result) -> {
            if (method.equals("fetch") && args[0] == Card.class && args[1].equals(original.cardId())) {
                return ((Mono<?>) result).flatMap(value -> {
                    int arrived = fetches.incrementAndGet();
                    if (arrived == 2) gate.tryEmitEmpty();
                    return arrived <= 2 ? gate.asMono().thenReturn(value) : Mono.just(value);
                });
            }
            return result;
        });
        var first = service(target);
        var second = service(target);
        var other = completion
            ? second.complete(actor, fixture.callsignId(), original.cardId(),
                new CardModels.CompleteCard(original.version(), Card.ProductionMethod.HANDWRITTEN))
            : second.edit(actor, fixture.callsignId(), original.cardId(), edit(original.version(), "核对地点B"));
        var results = await(Mono.zip(first.edit(actor, fixture.callsignId(), original.cardId(),
            edit(original.version(), "核对地点A")).materialize(), other.materialize()));
        var signals = List.of(results.getT1(), results.getT2());
        ensure(signals.stream().filter(signal -> signal.isOnNext()).count() == 1, "同版本卡片写入应只有一个成功");
        var failure = signals.stream().filter(signal -> signal.isOnError()).findFirst().orElseThrow().getThrowable();
        ensure(failure instanceof ResponseStatusException status && status.getStatusCode().value() == 409,
            "并发卡片写入未返回版本冲突");
        try {
            await(client.update(stale));
            throw new IllegalStateException("Halo 未拒绝真实旧版本写入");
        } catch (OptimisticLockingFailureException expected) {
            // Verifies the actual Extension store, not a mocked conflict.
        }
        var current = await(client.get(Card.class, original.cardId()));
        var mutations = events(original.cardId(), current.getSpec().updatedAt()).stream()
            .filter(event -> event.action().equals("MANUAL_UPDATE") || event.action().equals("COMPLETE")).toList();
        ensure(mutations.size() == 1 && current.getPendingAudit() == null, "竞争产生多次变更或未完成审计");
        ensure(await(service(client).create(actor, fixture.callsignId(), fixture.command()))
            .equals(await(service(client).get(actor, fixture.callsignId(), original.cardId()))), "创建重试覆盖了当前卡片");
        unchangedDependencies(actor, fixture);
        return Map.of("callsignId", fixture.callsignId(), "objectId", original.cardId(), "successes", 1,
            "conflicts", 1, "actualHaloStaleVersionRejected", true, "dependenciesUnchanged", true,
            "mutationEvents", mutations.size(), "winningStage", current.getSpec().stage().name());
    }

    private Map<String, Object> restartFixture() {
        var owner = new Actor("m701-probe-owner", false, true, true);
        String instanceId = instance(owner);
        var edit = fixture(owner, instanceId);
        var complete = fixture(owner, instanceId);
        var pendingEdit = service(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(edit.card().cardId())
                && event.action().equals("MANUAL_UPDATE")), false));
        expectStatus(503, () -> action(pendingEdit, owner, edit, false));
        var pendingComplete = service(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(complete.card().cardId())
                && event.action().equals("COMPLETE")), false));
        expectStatus(503, () -> action(pendingComplete, owner, complete, true));
        return Map.of("pendingLeftForActualRestart", true, "ownerUsername", owner.username(), "callsignId", instanceId,
            "edit", pendingEvidence(await(client.get(Card.class, edit.card().cardId())).getPendingAudit()),
            "complete", pendingEvidence(await(client.get(Card.class, complete.card().cardId())).getPendingAudit()));
    }

    private static Map<String, Object> pendingEvidence(AuditEvent event) {
        return Map.of("objectId", event.objectId(), "resource", event.resource(), "eventId", event.id(),
            "actor", event.actor(), "occurredAt", event.occurredAt().toString(),
            "eventDate", AuditWriter.dayOf(event.occurredAt()).toString());
    }

    private void unchangedDependencies(Actor actor, Fixture fixture) {
        var qso = await(client.get(Qso.class, fixture.qso().getMetadata().getName()));
        ensure(qso.getSpec().equals(fixture.qso().getSpec())
            && qso.getMetadata().getVersion().equals(fixture.qso().getMetadata().getVersion()), "制卡写入回写了 QSO");
        ensure(await(stock(client).summaries(actor, fixture.callsignId(), List.of(fixture.inventory().cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst())).equals(fixture.inventory()),
            "制卡内容或状态变化改变了库存");
    }

    private Fixture fixture(Actor actor, String instanceId) {
        var qsoOperations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        qsoOperations.indexesReady();
        var qsoService = new QsoService(client, callsigns, new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), qsoOperations,
            QsoProbeSupport.createReferences(client, access),
            com.bi1kbu.qsl.qso.QsoProbeSupport.createActivities(client, callsigns));
        var qso = await(qsoService.create(actor, instanceId, new ApiModels.CreateQso(key(), "2026-10-19", "00:00",
            "TEST-M103/P", "BG4ABC", "SSB", "20m", "14.25", "北京", null, null, "制卡测试通信地址", null,
            null, null, null, null, null, null, null, null, null, null)));
        var stock = stock(client);
        var design = await(stock.createDesign(actor, instanceId, new StockModels.CreateDesign(key(), "制卡测试卡款", null, new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, 1L, 18L)));

        var command = new CardModels.CreateCard(key(), design.cardDesignId(), List.of(qso.qsoId()));
        var card = await(service(client).create(actor, instanceId, command));
        return new Fixture(instanceId, card, command, await(client.get(Qso.class, qso.qsoId())),
            await(stock.summaries(actor, instanceId, List.of(design.cardDesignId())).map(inventoryPage -> inventoryPage.items().getFirst())));
    }

    private static CardModels.CardView action(CardService service, Actor actor, Fixture fixture, boolean completion) {
        return await(completion
            ? service.complete(actor, fixture.callsignId(), fixture.card().cardId(),
                new CardModels.CompleteCard(fixture.card().version(), Card.ProductionMethod.EXTERNAL_PRINT))
            : service.edit(actor, fixture.callsignId(), fixture.card().cardId(), edit(fixture.card().version(), "核对后的通联地点")));
    }

    private static CardModels.EditCard edit(Long version, String qth) {
        return new CardModels.EditCard(version, "2026-10-19", "00:00", "TEST-M103/P", "BG4ABC",
            "SSB", "20m", null, "北京", null, qth, "制卡测试通信地址", null,
            null, null, null, null, null, null, null, null, null);
    }

    private String instance(Actor actor) {
        return await(callsigns.create(actor, new ApiModels.CreateInstance(key(), "TEST-M103"))).callsignId();
    }

    private StockService stock(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new StockService(target, callsigns, operations, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new CardImageService(target), new com.bi1kbu.qsl.application.ApplicationReservations(target));
    }

    private CardService service(ReactiveExtensionClient target) {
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
                var error = Mono.error(new IllegalStateException("M1 production injected "
                    + (afterCommit ? "after commit" : "before write")));
                return afterCommit ? ((Mono<?>) result).then(error) : error;
            }
            return result;
        });
    }

    private ReactiveExtensionClient proxy(Intercept intercept) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try {
                    return intercept.apply(method.getName(), args, method.invoke(client, args));
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
            });
    }

    private List<AuditEvent> events(String id, Instant time) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(time))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(id)).toList()));
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static void expectStatus(int status, Runnable action) {
        try {
            action.run();
        } catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == status, "预期 HTTP " + status + "，实际 " + error.getStatusCode());
            return;
        }
        throw new IllegalStateException("预期 HTTP " + status + " 未发生");
    }

    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static String key() { return UUID.randomUUID().toString(); }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }

    private interface Intercept { Object apply(String method, Object[] args, Object result); }
    private record Fixture(String callsignId, CardModels.CardView card, CardModels.CreateCard command,
                           Qso qso, StockModels.DesignInventory inventory) { }
    public record Check(String name, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) { }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report, RuntimeException cause) { super(cause); this.report = report; }
    }
}
