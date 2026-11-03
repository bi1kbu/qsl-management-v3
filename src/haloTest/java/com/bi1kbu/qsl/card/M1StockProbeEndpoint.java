package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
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
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;

/** Isolated Halo stock/audit fault checks; excluded from the ordinary plugin JAR. */
@Component
public class M1StockProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M1StockProbeEndpoint(AccessControl access, ReactiveExtensionClient client, CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslstockprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "库存平台探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure -> json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无库存探针结果"))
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
        for (String resource : List.of("CardDesign", "CardBatch")) {
            for (boolean afterCommit : new boolean[] {false, true}) {
                String timing = afterCommit ? "after-commit" : "before-write";
                for (String phase : List.of("audit", "ack", "business")) {
                    check(checks, started, resource + "-" + phase + "-" + timing,
                        () -> failure(actor, resource, phase, afterCommit));
                }
            }
        }
        check(checks, started, "stock-list-scope-pagination-and-design-filter", () -> listing(actor));
        check(checks, started, "legacy-stock-without-pending-keeps-history", () -> legacy(actor));
        check(checks, started, "restart-pending-stock-fixture", this::restartFixture);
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

    private Map<String, Object> failure(Actor actor, String resource, String phase, boolean afterCommit) {
        String instanceId = instance(actor);
        var ready = service(client);
        var design = new StockModels.CreateDesign(key(), "M1 库存故障卡款", null);
        String designId = RequestIdentity.name("card-design", instanceId + ":" + actor.username(), design.requestId());
        var batch = new StockModels.CreateBatch(key(), designId, "M1 库存故障批次", 20L, 18L);
        boolean isDesign = resource.equals("CardDesign");
        if (!isDesign) {
            await(ready.createDesign(actor, instanceId, design));
        }
        String id = isDesign ? designId
            : RequestIdentity.name("card-batch", instanceId + ":" + actor.username(), batch.requestId());
        Predicate<Object> match = value -> {
            if (phase.equals("audit")) {
                return value instanceof DailyAudit day
                    && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(id));
            }
            if (isDesign && value instanceof CardDesign item && item.getMetadata().getName().equals(id)) {
                return phase.equals("business") ? item.getPendingAudit() != null : item.getPendingAudit() == null;
            }
            if (!isDesign && value instanceof CardBatch item && item.getMetadata().getName().equals(id)) {
                return phase.equals("business") ? item.getPendingAudit() != null : item.getPendingAudit() == null;
            }
            return false;
        };
        var broken = service(failing(match, afterCommit));
        expectStatus(503, () -> create(broken, actor, instanceId, isDesign, design, batch));
        var stored = isDesign ? await(client.fetch(CardDesign.class, id)) : await(client.fetch(CardBatch.class, id));
        ensure((stored == null) == (phase.equals("business") && !afterCommit), "业务提交结果与注入阶段不一致");
        AuditEvent pending = stored instanceof CardDesign item ? item.getPendingAudit()
            : stored instanceof CardBatch item ? item.getPendingAudit() : null;
        if (stored != null) {
            ensure((pending == null) == (phase.equals("ack") && afterCommit), "持久待补事件状态不符合注入阶段");
        }
        if (!phase.equals("audit")) {
            expectStatus(503, () -> await(broken.listDesigns(actor, instanceId, 1, 20)));
            expectStatus(503, () -> await(broken.listBatches(actor, instanceId, null, 1, 20)));
        } else if (isDesign) {
            ensure(await(broken.pendingDesigns(actor, instanceId, 1, 20)).items().stream()
                .anyMatch(item -> item.cardDesignId().equals(id)), "卡款待补项不可发现");
            expectStatus(409, () -> await(broken.createBatch(actor, instanceId, batch)));
        } else {
            ensure(await(broken.pendingBatches(actor, instanceId, designId, 1, 20)).items().stream()
                .anyMatch(item -> item.batchId().equals(id)), "批次待补项不可发现");
        }
        // These injected failures occur before calling storage or after its completed commit.
        // A fresh local queue is safe here; actual-process restart is verified with the retained fixture below.
        var resumed = service(client);
        create(resumed, actor, instanceId, isDesign, design, batch);
        create(resumed, actor, instanceId, isDesign, design, batch);
        Instant createdAt;
        if (isDesign) {
            var current = await(resumed.retryDesignAudit(actor, instanceId, id));
            ensure(!current.auditPending(), "卡款审计未补完");
            ensure(await(resumed.listDesigns(actor, instanceId, 1, 20)).total() == 1, "重试重复创建卡款");
            createdAt = current.createdAt();
        } else {
            var current = await(resumed.retryBatchAudit(actor, instanceId, id));
            ensure(!current.auditPending() && current.available() == 18 && current.occupied() == 0,
                "批次补记更改了库存基准或占用");
            ensure(await(resumed.listBatches(actor, instanceId, designId, 1, 20)).total() == 1, "重试重复创建批次");
            createdAt = current.createdAt();
        }
        var entries = events(id, createdAt);
        ensure(entries.size() == 1 && entries.getFirst().actor().equals(actor.username()), "审计丢失或重复");
        ensure(pending == null || entries.getFirst().withRecordedAt(null).equals(pending.withRecordedAt(null)), "补记改变了原事件的身份、时间或内容");
        return Map.of("callsignId", instanceId, "objectId", id, "resource", resource, "phase", phase,
            "afterCommit", afterCommit, "businessSavedBeforeRecovery", stored != null,
            "eventCountAfterTwoRetries", entries.size(), "eventId", entries.getFirst().id());
    }

    private Map<String, Object> listing(Actor actor) {
        String own = instance(actor);
        String other = instance(actor);
        var stock = service(client);
        var first = await(stock.createDesign(actor, own, new StockModels.CreateDesign(key(), "第一页卡款", null)));
        var second = await(stock.createDesign(actor, own, new StockModels.CreateDesign(key(), "第二页卡款", null)));
        var foreign = await(stock.createDesign(actor, other, new StockModels.CreateDesign(key(), "其他实例卡款", null)));
        var firstPage = await(stock.listDesigns(actor, own, 1, 1));
        var secondPage = await(stock.listDesigns(actor, own, 2, 1));
        ensure(firstPage.total() == 2 && secondPage.total() == 2 && firstPage.items().size() == 1
            && secondPage.items().size() == 1
            && !firstPage.items().getFirst().cardDesignId().equals(secondPage.items().getFirst().cardDesignId()),
            "卡款分页总数或边界不正确");
        await(stock.createBatch(actor, own, new StockModels.CreateBatch(key(), first.cardDesignId(), "一批", 20L, 18L)));
        await(stock.createBatch(actor, own, new StockModels.CreateBatch(key(), first.cardDesignId(), "二批", 10L, 0L)));
        await(stock.createBatch(actor, own, new StockModels.CreateBatch(key(), second.cardDesignId(), "三批", 0L, 0L)));
        var batches = await(stock.listBatches(actor, own, first.cardDesignId(), 1, 1));
        ensure(batches.total() == 2 && batches.items().size() == 1
            && batches.items().getFirst().cardDesignId().equals(first.cardDesignId()), "批次卡款索引或分页不正确");
        ensure(await(stock.listBatches(actor, own, null, 1, 20)).total() == 3, "实例批次列表缺失");
        expectStatus(404, () -> await(stock.listBatches(actor, own, foreign.cardDesignId(), 1, 20)));
        ensure(await(stock.pendingDesigns(actor, own, 1, 20)).total() == 0
            && await(stock.pendingBatches(actor, own, null, 1, 20)).total() == 0, "已完成事件残留待补索引");
        return Map.of("callsignId", own, "otherCallsignId", other, "designTotal", 2, "batchTotal", 3,
            "filteredBatchTotal", 2, "pageSize", 1, "foreignDesignFilterStatus", 404);
    }

    private Map<String, Object> legacy(Actor actor) {
        String instanceId = instance(actor);
        Instant now = Instant.now();
        var design = new CardDesign();
        design.setMetadata(RequestIdentity.metadata("m1-legacy-design-" + key()));
        design.setSpec(new CardDesign.Spec(instanceId, "既有无审计卡款", actor.username(), now, actor.username(), now));
        design = await(client.create(design));
        var batch = new CardBatch();
        batch.setMetadata(RequestIdentity.metadata("m1-legacy-batch-" + key()));
        batch.setSpec(new CardBatch.Spec(instanceId, design.getMetadata().getName(), "既有无审计批次", 2, 2,
            actor.username(), now, actor.username(), now));
        batch = await(client.create(batch));
        var stock = service(client);
        var currentDesign = await(stock.retryDesignAudit(actor, instanceId, design.getMetadata().getName()));
        var currentBatch = await(stock.retryBatchAudit(actor, instanceId, batch.getMetadata().getName()));
        ensure(currentDesign.version().equals(design.getMetadata().getVersion())
            && currentBatch.version().equals(batch.getMetadata().getVersion()), "无待补旧对象被写入");
        ensure(events(currentDesign.cardDesignId(), now).isEmpty() && events(currentBatch.batchId(), now).isEmpty(),
            "为旧对象虚构了创建历史");
        return Map.of("callsignId", instanceId, "cardDesignId", currentDesign.cardDesignId(),
            "batchId", currentBatch.batchId(), "fabricatedEvents", 0, "versionsUnchanged", true);
    }

    private Map<String, Object> restartFixture() {
        var owner = new Actor("m701-probe-owner", false, true, true);
        String instanceId = instance(owner);
        var ready = service(client);
        var batchDesign = await(ready.createDesign(owner, instanceId, new StockModels.CreateDesign(key(), "重启批次依赖卡款", null)));
        var design = new StockModels.CreateDesign(key(), "M1 重启待补卡款", null);
        String designId = RequestIdentity.name("card-design", instanceId + ":" + owner.username(), design.requestId());
        var batch = new StockModels.CreateBatch(key(), batchDesign.cardDesignId(), "M1 重启待补批次", 20L, 18L);
        String batchId = RequestIdentity.name("card-batch", instanceId + ":" + owner.username(), batch.requestId());
        var brokenDesign = service(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(designId)), false));
        expectStatus(503, () -> await(brokenDesign.createDesign(owner, instanceId, design)));
        var brokenBatch = service(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(batchId)), false));
        expectStatus(503, () -> await(brokenBatch.createBatch(owner, instanceId, batch)));
        var designPending = await(client.get(CardDesign.class, designId)).getPendingAudit();
        var batchPending = await(client.get(CardBatch.class, batchId)).getPendingAudit();
        ensure(designPending != null && batchPending != null, "重启待补样本未保存");
        ensure(await(ready.pendingDesigns(owner, instanceId, 1, 20)).total() == 1
            && await(ready.pendingBatches(owner, instanceId, null, 1, 20)).total() == 1, "持久样本无法列出");
        return Map.of("callsignId", instanceId, "ownerUsername", owner.username(),
            "design", pendingEvidence(designPending), "batch", pendingEvidence(batchPending),
            "batchDesignId", batchDesign.cardDesignId(), "pendingLeftForActualRestart", true);
    }

    private static Map<String, Object> pendingEvidence(AuditEvent event) {
        return Map.of("objectId", event.objectId(), "resource", event.resource(), "eventId", event.id(),
            "actor", event.actor(), "occurredAt", event.occurredAt().toString(),
            "eventDate", AuditWriter.dayOf(event.occurredAt()).toString());
    }

    private static void create(StockService stock, Actor actor, String instanceId, boolean design,
                               StockModels.CreateDesign designInput, StockModels.CreateBatch batchInput) {
        if (design) await(stock.createDesign(actor, instanceId, designInput));
        else await(stock.createBatch(actor, instanceId, batchInput));
    }

    private String instance(Actor actor) {
        return await(callsigns.create(actor, new ApiModels.CreateInstance(key(), "TEST-M102"))).callsignId();
    }

    private StockService service(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new StockService(target, callsigns, operations, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(target));
    }

    private ReactiveExtensionClient failing(Predicate<Object> match, boolean afterCommit) {
        var fail = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try {
                    var result = method.invoke(client, args);
                    if ((method.getName().equals("create") || method.getName().equals("update"))
                        && match.test(args[0]) && fail.getAndSet(false)) {
                        var error = Mono.error(new IllegalStateException("M1 stock injected "
                            + (afterCommit ? "after commit" : "before write")));
                        return afterCommit ? ((Mono<?>) result).then(error) : error;
                    }
                    return result;
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
            });
    }

    private List<AuditEvent> events(String objectId, Instant time) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(time))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(objectId)).toList()));
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static void expectStatus(int expected, Runnable action) {
        try {
            action.run();
        } catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "预期 HTTP " + expected + "，实际 " + error.getStatusCode());
            return;
        }
        throw new IllegalStateException("预期 HTTP " + expected + " 未发生");
    }

    private static <T> T await(Mono<T> value) {
        return value.block(WAIT);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }

    public record Check(String name, boolean passed, Map<String, Object> evidence, String failure) {
    }

    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) {
    }

    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report, RuntimeException cause) {
            super(cause);
            this.report = report;
        }
    }
}
