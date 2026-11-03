package com.bi1kbu.qsl.cardbuild;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.card.CardDesign;
import com.bi1kbu.qsl.card.CardImage;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.QsoSelection;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Real Extension storage fixture included only in the explicit halo-test JAR. */
@Component
public class M4CardBuildProbeEndpoint implements CustomEndpoint {
    private static final Logger LOG = LoggerFactory.getLogger(M4CardBuildProbeEndpoint.class);
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final AuditWriter audit;
    private final QsoSelection selection;
    private final StockService stock;
    private final CardService cards;
    private final CardImageService images;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;
    private volatile RecoveryReport lastRecovery;

    public M4CardBuildProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                    CallsignService callsigns, QsoService qsos, AuditWriter audit,
                                    QsoSelection selection, StockService stock, CardService cards,
                                    CardImageService images) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.audit = audit;
        this.selection = selection;
        this.stock = stock;
        this.cards = cards;
        this.images = images;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm4buildprobe.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify-storage", request -> onlyProbePort(request).then(access.currentActor()).flatMap(actor -> {
                if (!actor.superuser()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "批量建卡存储探针仅允许超管执行"));
                }
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "批量建卡存储探针正在执行"));
                }
                return Mono.fromCallable(this::verify).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false))
                    .flatMap(report -> json(report.passed() ? HttpStatus.OK
                        : HttpStatus.INTERNAL_SERVER_ERROR, report));
            }))
            .GET("/result", request -> onlyProbePort(request).then(access.currentActor()).flatMap(actor -> {
                if (!actor.superuser()) {
                    return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "批量建卡存储探针仅允许超管查看"));
                }
                return lastReport == null
                    ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无探针结果"))
                    : json(lastReport.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR,
                        lastReport);
            }))
            .POST("/prepare-restart", request -> onlyProbePort(request).then(access.currentActor())
                .flatMap(actor -> {
                    if (!actor.superuser()) {
                        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                            "批量建卡恢复探针仅允许超管执行"));
                    }
                    if (!running.compareAndSet(false, true)) {
                        return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                            "批量建卡探针正在执行"));
                    }
                    return Mono.fromCallable(() -> prepareRestart(actor))
                        .subscribeOn(Schedulers.boundedElastic())
                        .doFinally(signal -> running.set(false))
                        .flatMap(report -> json(report.passed() ? HttpStatus.OK
                            : HttpStatus.INTERNAL_SERVER_ERROR, report));
                }))
            .GET("/restart-result", request -> onlyProbePort(request).then(access.currentActor())
                .flatMap(actor -> {
                    if (!actor.superuser()) {
                        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                            "批量建卡恢复探针仅允许超管查看"));
                    }
                    return lastRecovery == null
                        ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                            "本进程尚无恢复探针结果"))
                        : json(lastRecovery.passed() ? HttpStatus.OK
                            : HttpStatus.INTERNAL_SERVER_ERROR, lastRecovery);
                }))
            .build();
    }

    private static Mono<Void> onlyProbePort(ServerRequest request) {
        return (request.uri().getPort() == 8091 || request.uri().getPort() == 8092) ? Mono.empty() : Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在8091/8092测试实例可用"));
    }

    private Report verify() {
        String id = "m4-build-storage-" + UUID.randomUUID();
        var ids = new ArrayList<String>(5000);
        var plan = new ArrayList<CardBuildTask.PlanCard>(5000);
        for (int number = 1; number <= 5000; number++) {
            String qsoId = "m4-qso-" + UUID.nameUUIDFromBytes(Integer.toString(number)
                .getBytes(StandardCharsets.UTF_8));
            ids.add(qsoId);
            plan.add(new CardBuildTask.PlanCard(number, List.of(new CardBuildTask.QsoHint(
                qsoId, (long) number, "BI1KBU/P", "JA1ABC/P", "2025-10-23", "09:15:00",
                "SSB", "20m", "14.200")), null));
        }
        var task = new CardBuildTask();
        task.setMetadata(RequestIdentity.metadata(id));
        Instant now = Instant.now();
        var stock = new CardBuildTask.StockSnapshot(
            new CardBuildTask.DesignSnapshot("m4-design-probe", 1L, "Probe design",
                CardDesign.Purpose.QSL, 1L,
                new CardImage("m4-image-probe", "/m4-image-probe")),
            new CardBuildTask.BatchSnapshot("m4-batch-probe", 1L, "Probe batch", 5000L, 0L));
        task.setSpec(new CardBuildTask.Spec("m4-storage-probe", "m4-batch-probe",
            CardBuildTask.Scope.SELECTED, null, "m4-storage-probe", plan,
            stock, "m4-storage-probe", now, now));
        task.setAdoptedStock(stock);
        int bytes = JsonUtils.objectToJson(task).getBytes(StandardCharsets.UTF_8).length;
        try {
            var saved = client.create(task).block(WAIT);
            var loaded = client.get(CardBuildTask.class, id).block(WAIT);
            if (saved == null || loaded == null || loaded.getSpec().plan().size() != 5000
                || !loaded.getSpec().plan().equals(plan)
                || !loaded.getSpec().plan().stream()
                    .flatMap(card -> card.qsos().stream()).map(CardBuildTask.QsoHint::qsoId)
                    .toList().equals(ids)) {
                throw new IllegalStateException("5000 条计划写入后读取内容不一致");
            }
            lastReport = new Report(true, id, bytes, 5000,
                ManagementFactory.getRuntimeMXBean().getStartTime(), null);
        } catch (Exception error) {
            LOG.error("M4 5000-card Extension storage probe failed for {}", id, error);
            lastReport = new Report(false, id, bytes, 5000,
                ManagementFactory.getRuntimeMXBean().getStartTime(), error.getClass().getSimpleName());
        }
        return lastReport;
    }

    /** Leaves a real card committed and its receipt absent for the normal JAR to recover after restart. */
    private RecoveryReport prepareRestart(Actor actor) {
        String instanceId = null;
        String taskId = null;
        String qsoId = null;
        String expectedCardId = null;
        CardBuildService isolated = null;
        try {
            String marker = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            var instance = callsigns.create(actor,
                new ApiModels.CreateInstance(UUID.randomUUID().toString(), "M4-REC-" + marker)).block(WAIT);
            if (instance == null) { throw new IllegalStateException("实例创建没有结果"); }
            instanceId = instance.callsignId();
            var design = stock.createDesign(actor, instanceId,
                new StockModels.CreateDesign(UUID.randomUUID().toString(), "M4 恢复探针卡款", null))
                .block(WAIT);
            if (design == null) { throw new IllegalStateException("卡款创建没有结果"); }
            var batch = stock.createBatch(actor, instanceId,
                new StockModels.CreateBatch(UUID.randomUUID().toString(), design.cardDesignId(),
                    "M4 恢复探针批次", 1L, 1L)).block(WAIT);
            if (batch == null) { throw new IllegalStateException("批次创建没有结果"); }
            var qso = qsos.create(actor, instanceId,
                new ApiModels.CreateQso(UUID.randomUUID().toString(), "2026-10-18", "12:00",
                    "M4-REC", "BG4ABC", "SSB", "20m", null, "北京", null, null,
                    "探针原始邮寄地址", null, null, null, null, null, null, null, null, null,
                    null, null)).block(WAIT);
            if (qso == null) { throw new IllegalStateException("QSO 创建没有结果"); }
            qsoId = qso.qsoId();

            var attemptedReceipt = new CountDownLatch(1);
            var proxyClient = (ReactiveExtensionClient) Proxy.newProxyInstance(
                ReactiveExtensionClient.class.getClassLoader(),
                new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("create") && args != null && args.length > 0
                        && args[0] instanceof CardBuildItem) {
                        return Mono.defer(() -> {
                            attemptedReceipt.countDown();
                            return Mono.error(new IllegalStateException(
                                "M4 probe: CardBuildItem write deliberately interrupted"));
                        });
                    }
                    try { return method.invoke(client, args); }
                    catch (InvocationTargetException error) { throw error.getCause(); }
                });
            var isolatedOperations = new CardBuildOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
            isolated = new CardBuildService(proxyClient, callsigns, isolatedOperations, audit,
                access, selection, stock, cards, images);
            isolated.start();
            var draft = isolated.create(actor, instanceId,
                new CardBuildModels.Create(UUID.randomUUID().toString(), batch.batchId(),
                    CardBuildTask.Scope.SELECTED, List.of(qsoId), null)).block(WAIT);
            if (draft == null || draft.totalCards() != 1) {
                throw new IllegalStateException("恢复探针计划不是单卡");
            }
            taskId = draft.id();
            String cardRequest = UUID.nameUUIDFromBytes((taskId + ":card:1")
                .getBytes(StandardCharsets.UTF_8)).toString();
            expectedCardId = RequestIdentity.name("card", instanceId + ":" + actor.username(),
                cardRequest);
            isolated.confirm(actor, instanceId, taskId,
                new CardBuildModels.Continue(draft.version(), null, null)).block(WAIT);
            if (!attemptedReceipt.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("未触发预定的逐卡回执故障");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (isolatedOperations.available() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            if (isolatedOperations.available()) {
                throw new IllegalStateException("回执故障未置为待核对状态");
            }
            var card = client.get(Card.class, expectedCardId).block(WAIT);
            var task = client.get(CardBuildTask.class, taskId).block(WAIT);
            String itemId = "card-build-item-" + UUID.nameUUIDFromBytes((taskId + ":1")
                .getBytes(StandardCharsets.UTF_8));
            boolean receiptExists = Boolean.TRUE.equals(client.fetch(CardBuildItem.class, itemId)
                .hasElement().block(WAIT));
            if (card == null || task == null || task.getState() != CardBuildTask.State.RUNNING
                || receiptExists || card.getSpec().qsoSnapshots().size() != 1
                || !qsoId.equals(card.getSpec().qsoSnapshots().getFirst().qsoId())) {
                throw new IllegalStateException("未形成卡已落库、回执缺失、任务仍 RUNNING 的恢复断点");
            }
            lastRecovery = new RecoveryReport(true, instanceId, taskId, qsoId,
                expectedCardId, batch.batchId(), task.getMetadata().getVersion(),
                ManagementFactory.getRuntimeMXBean().getStartTime(), null);
        } catch (Exception error) {
            LOG.error("M4 card build restart probe failed for task {}", taskId, error);
            lastRecovery = new RecoveryReport(false, instanceId, taskId, qsoId,
                expectedCardId, null, null,
                ManagementFactory.getRuntimeMXBean().getStartTime(),
                error.getClass().getSimpleName());
        } finally {
            if (isolated != null) { isolated.stop(); }
        }
        return lastRecovery;
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object report) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(report);
    }

    public record Report(boolean passed, String taskId, int jsonBytes, int qsoCount,
                         long processStartMillis, String errorType) { }
    public record RecoveryReport(boolean passed, String callsignId, String taskId, String qsoId,
                                 String expectedCardId, String batchId, Long taskVersion,
                                 long processStartMillis, String errorType) { }
}
