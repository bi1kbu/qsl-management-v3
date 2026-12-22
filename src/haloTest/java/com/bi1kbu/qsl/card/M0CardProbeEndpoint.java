package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFields;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoProbeSupport;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Included only in the explicitly built probe JAR, never in the normal plugin artifact. */
@Component
public class M0CardProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(30);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M0CardProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                               CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "M0 卡片平台探针正在执行"));
                }
                return Mono.fromCallable(() -> verify(actor))
                    .subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false))
                    .cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure ->
                        json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .POST("/verify-m404", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "平台探针正在执行"));
                }
                return Mono.fromCallable(() -> verifyM404(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure -> json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> {
                var report = lastReport;
                return report == null
                    ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "当前进程尚无平台探针报告"))
                    : json(HttpStatus.OK, report);
            }))
            .build();
    }

    private QsoService qsoService() {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new QsoService(client, callsigns, new com.bi1kbu.qsl.audit.AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), operations,
            QsoProbeSupport.createReferences(client, access),
            com.bi1kbu.qsl.qso.QsoProbeSupport.createActivities(client, callsigns));
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser()
            ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "平台探针仅允许超级管理员执行和查看")));
    }

    private Report verify(Actor actor) {
        var run = new Run(UUID.randomUUID().toString(), Instant.now(), actor);
        check(run, "platform-concurrent-unique", () -> concurrentUnique(actor));
        check(run, "platform-multiple-qso-rollback", () -> multipleQsoRollback(actor));
        check(run, "platform-duplicate-name", () -> duplicateName(actor));
        check(run, "platform-stale-version", () -> staleVersion(actor));
        check(run, "platform-missing-index", this::missingIndex);
        check(run, "service-index-not-ready", () -> notReady(actor));
        check(run, "service-soft-delete-release", () -> softDeleteRelease(actor));
        check(run, "service-independent-snapshots", () -> independentSnapshots(actor));
        check(run, "service-negative-inventory", () -> negativeInventory(actor));
        for (var fault : Fault.values()) {
            check(run, "service-create-" + fault.name().toLowerCase(),
                () -> failedCreate(actor, fault));
            check(run, "service-release-" + fault.name().toLowerCase(),
                () -> failedRelease(actor, fault));
        }
        lastReport = run.report(true, Instant.now());
        return lastReport;
    }

    private Report verifyM404(Actor actor) {
        var run = new Run(UUID.randomUUID().toString(), Instant.now(), actor);
        check(run, "summary-negative-design-preserves-other-availability", () -> summaryAnomaly(actor));
        check(run, "summary-index-errors-never-become-zero", () -> summaryFailure(actor));
        check(run, "delivery-pending-after-membership-removed", () -> returnPendingQuery(actor));
        lastReport = run.report(true, Instant.now());
        return lastReport;
    }

    private Map<String, Object> summaryAnomaly(Actor actor) {
        var fixture = fixture(actor, "m404-negative", 1);
        await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        var services = services(client);
        var healthy = await(services.stock().createDesign(actor, fixture.callsignId(),
            new StockModels.CreateDesign(requestId(), "正常卡款", null, new CardDesign.Usages(true, false, false),
                null, true, 1L, 5L)));
        var summaries = await(services.stock().summaries(actor, fixture.callsignId(),
            List.of(fixture.designId(), healthy.cardDesignId()))).items();
        var negative = summaries.stream().filter(item -> item.cardDesignId().equals(fixture.designId()))
            .findFirst().orElseThrow();
        var usable = summaries.stream().filter(item -> item.cardDesignId().equals(healthy.cardDesignId()))
            .findFirst().orElseThrow();
        ensure(negative.creatable() == 0 && negative.anomaly() && negative.available() == -1
                && usable.creatable() == 5 && !usable.anomaly(),
            "负库存被掩盖或错误扣减其他正常卡款");
        var another = qso(fixture);
        expectStatus(409, () -> await(services.cards().create(actor, fixture.callsignId(), command(fixture, another))));
        var card = await(services.cards().create(actor, fixture.callsignId(),
            new CardModels.CreateCard(requestId(), healthy.cardDesignId(), List.of(another.getMetadata().getName()))));
        ensure(await(services.stock().summaries(actor, fixture.callsignId(), List.of(healthy.cardDesignId())))
            .items().getFirst().creatable() == 4, "正常卡款新建未反映到库存");
        return evidence(fixture, "available", -1, "creatable", 0, "anomaly", true,
            "healthyDesignId", healthy.cardDesignId(), "healthyCreatable", 4, "cardId", card.cardId());
    }

    private Map<String, Object> summaryFailure(Actor actor) {
        var fixture = fixture(actor, "m404-index", 5);
        for (boolean empty : List.of(false, true)) {
            var target = (ReactiveExtensionClient) Proxy.newProxyInstance(
                ReactiveExtensionClient.class.getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("countBy") && args[0] == Card.class) {
                        return empty ? Mono.empty() : Mono.error(new IllegalStateException("injected count failure"));
                    }
                    try { return method.invoke(client, args); }
                    catch (InvocationTargetException error) { throw error.getCause(); }
                });
            expectStatus(503, () -> await(services(target).stock().summaries(actor, fixture.callsignId(),
                List.of(fixture.designId()))));
        }
        var stopped = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        var service = new StockService(client, callsigns, stopped, new com.bi1kbu.qsl.audit.AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())),
            new CardImageService(client), new com.bi1kbu.qsl.application.ApplicationReservations(client));
        expectStatus(503, () -> await(service.summaries(actor, fixture.callsignId(), List.of(fixture.designId()))));
        ensure(await(services(client).stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())))
            .items().getFirst().creatable() == 5, "故障检查改变了库存");
        return evidence(fixture, "injectedCountFailure", 503, "injectedEmptyCount", 503,
            "localIndexesNotReady", 503, "realInventoryUnchanged", 5);
    }

    private Map<String, Object> returnPendingQuery(Actor actor) {
        var fixture = fixture(actor, "m404-return", 5);
        var first = await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        var second = await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        var parcel = new com.bi1kbu.qsl.parcel.Parcel();
        var now = Instant.now();
        parcel.setMetadata(RequestIdentity.metadata("m404-return-" + requestId()));
        var group = new com.bi1kbu.qsl.parcel.Parcel.ConfirmationGroup(requestId(), fixture.callsignId(),
            "BI1M404", "BG4ABC", List.of(first.getMetadata().getName()), requestId(), null);
        parcel.setSpec(new com.bi1kbu.qsl.parcel.Parcel.Spec(
            new com.bi1kbu.qsl.parcel.Parcel.Contact("测试", null, "测试地址", null, null, null, null), requestId(),
            List.of(group), null, actor.username(), now, actor.username(), now));
        String movementId = requestId();
        parcel.setRemovals(List.of(new com.bi1kbu.qsl.parcel.Parcel.Removal(movementId, first.getMetadata().getName(),
            0L, first.getMetadata().getVersion(), actor.username(), now)));
        parcel.setAssignments(List.of(new com.bi1kbu.qsl.parcel.Parcel.Assignment(first.getMetadata().getName(), group.groupId())));
        parcel.setPendingAudits(List.of(new AuditEvent(parcel.getMetadata().getName() + ":remove_card:" + movementId,
            now, actor.username(), fixture.callsignId(), "Parcel", parcel.getMetadata().getName(), "REMOVE_CARD",
            List.of(new AuditEvent.Change("movementRequestId", null, movementId)))));
        parcel = await(client.create(parcel));
        var services = services(client);
        var query = CardQuery.of(fixture.designId(), "CREATION", "false", "OPERATION_PENDING", 1, 1);
        ensure(await(services.cards().list(actor, fixture.callsignId(), query)).total() == 1,
            "未移出包裹的移出待寄审计未列为处理中");
        parcel.setSpec(parcel.getSpec().returned(first.getMetadata().getName(), actor.username(), now));
        parcel = await(client.update(parcel));
        var result = await(services.cards().list(actor, fixture.callsignId(), query));
        ensure(result.total() == 1 && result.items().getFirst().cardId().equals(first.getMetadata().getName()),
            "已移出包裹但未完成的移出待寄审计被误判未打包");
        ensure(await(services.cards().list(actor, fixture.callsignId(),
            CardQuery.of(null, null, null, "OPERATION_PENDING", 2, 1))).items().isEmpty(),
            "寄送过滤分页边界不正确");
        ensure(await(services.cards().list(actor, fixture.callsignId(),
            CardQuery.of(null, null, null, "UNPACKED", 1, 10))).items().getFirst().cardId()
            .equals(second.getMetadata().getName()), "未打包过滤误含审计未完成的移出待寄");
        parcel.setPendingAudits(List.of());
        await(client.update(parcel));
        ensure(await(services.cards().list(actor, fixture.callsignId(), query)).total() == 0,
            "已完成退包仍列为处理中");
        ensure(await(services.cards().list(actor, fixture.callsignId(),
            CardQuery.of(null, null, null, "UNPACKED", 1, 10))).total() == 2, "已退空包裹仍占寄送状态");
        return evidence(fixture, "pendingBeforeAndAfterRemoval", 1, "completedPending", 0,
            "unpackedAfterCompletion", 2, "cardDesignId", fixture.designId());
    }

    private void check(Run run, String name, Supplier<Map<String, Object>> test) {
        Instant started = Instant.now();
        try {
            var evidence = test.get();
            run.checks.add(new Check(name, true, started, Instant.now(), evidence, null, null));
            lastReport = run.report(false, null);
        } catch (RuntimeException error) {
            run.checks.add(new Check(name, false, started, Instant.now(), Map.of(),
                error.getClass().getName(), error.getMessage()));
            lastReport = run.report(false, Instant.now());
            throw new ProbeFailure(lastReport, error);
        }
    }

    private Map<String, Object> concurrentUnique(Actor actor) {
        var fixture = fixture(actor, "concurrent", 10);
        var qso = qso(fixture);
        var first = rawCard(fixture, List.of(qso));
        var second = rawCard(fixture, List.of(qso));
        var results = await(Mono.zip(client.create(first).materialize(),
            client.create(second).materialize()));
        var signals = List.of(results.getT1(), results.getT2());
        long successes = signals.stream().filter(Signal::hasValue).count();
        long conflicts = signals.stream().filter(signal -> signal.getThrowable() instanceof DuplicateKeyException)
            .count();
        ensure(successes == 1 && conflicts == 1,
            "两个不同 Card 名称并发争用一个 QSO，必须恰好一次成功和一次唯一冲突：" + signals);
        long persisted = (await(client.fetch(Card.class, first.getMetadata().getName()).hasElement()) ? 1 : 0)
            + (await(client.fetch(Card.class, second.getMetadata().getName()).hasElement()) ? 1 : 0);
        ensure(persisted == 1 && count(qso.getMetadata().getName()) == 1,
            "唯一冲突后数据库或当前关联索引存在重复卡片");
        return evidence(fixture, "successes", successes, "uniqueConflicts", conflicts,
            "persistedCards", persisted, "currentAssociations", count(qso.getMetadata().getName()));
    }

    private Map<String, Object> multipleQsoRollback(Actor actor) {
        var fixture = fixture(actor, "multi-rollback", 10);
        var first = qso(fixture);
        var second = qso(fixture);
        var candidate = rawCard(fixture, List.of(first, second));
        // Make the later index key conflict, exercising rollback after the earlier key was inserted.
        var indexOrder = new ArrayList<>(candidate.currentQsoIds());
        String freeId = indexOrder.getFirst();
        String occupiedId = indexOrder.getLast();
        var blockerQso = first.getMetadata().getName().equals(occupiedId) ? first : second;
        await(client.create(rawCard(fixture, List.of(blockerQso))));
        var error = expect(DuplicateKeyException.class, () -> await(client.create(candidate)));
        ensure(!await(client.fetch(Card.class, candidate.getMetadata().getName()).hasElement()),
            "多 QSO 唯一冲突后仍持久化了失败卡片");
        ensure(count(freeId) == 0 && count(occupiedId) == 1,
            "多 QSO 唯一冲突后留下部分关联索引");
        var freeQso = first.getMetadata().getName().equals(freeId) ? first : second;
        await(client.create(rawCard(fixture, List.of(freeQso))));
        ensure(count(freeId) == 1, "已回滚的 QSO 不能再次成功建卡");
        return evidence(fixture, "candidateId", candidate.getMetadata().getName(),
            "indexOrder", indexOrder, "failureType", error.getClass().getName(),
            "failedCardPersisted", false, "freeQsoReused", true);
    }

    private Map<String, Object> duplicateName(Actor actor) {
        var fixture = fixture(actor, "duplicate-name", 10);
        var qso = qso(fixture);
        var card = rawCard(fixture, List.of(qso));
        await(client.create(card));
        var duplicate = rawCard(fixture, List.of(qso));
        duplicate.getMetadata().setName(card.getMetadata().getName());
        var error = expect(ResponseStatusException.class, () -> await(client.create(duplicate)));
        ensure(error.getClass().getName().equals("run.halo.app.infra.exception.DuplicateNameException"),
            "同名创建未返回已核实的 Halo DuplicateNameException：" + error.getClass().getName());
        ensure(count(qso.getMetadata().getName()) == 1, "同名冲突改变了当前 QSO 关联计数");
        return evidence(fixture, "cardId", card.getMetadata().getName(),
            "failureType", error.getClass().getName(), "currentAssociations", 1);
    }

    private Map<String, Object> staleVersion(Actor actor) {
        var fixture = fixture(actor, "stale-version", 10);
        var created = await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        String cardId = created.getMetadata().getName();
        var old = await(client.get(Card.class, cardId));
        long originalVersion = old.getMetadata().getVersion();
        created.setSpec(created.getSpec().deletedBy(actor.username(), Instant.now()));
        var updated = await(client.update(created));
        old.setSpec(old.getSpec().releasedBy(actor.username(), Instant.now()));
        var error = expect(OptimisticLockingFailureException.class, () -> await(client.update(old)));
        var persisted = await(client.get(Card.class, cardId));
        ensure(persisted.getSpec().deleted() && !persisted.getSpec().released(),
            "过期对象版本覆盖了数据库中的卡片状态");
        return evidence(fixture, "cardId", cardId, "originalVersion", originalVersion,
            "currentVersion", updated.getMetadata().getVersion(),
            "failureType", error.getClass().getName(), "staleUpdatePersisted", false);
    }

    private Map<String, Object> missingIndex() {
        var error = expect(IllegalArgumentException.class, () -> await(client.countBy(Card.class,
            ListOptions.builder().andQuery(equal("spec.m0ProbeUnregistered", "value")).build())));
        return Map.of("failureType", error.getClass().getName(), "returnedZero", false);
    }

    private Map<String, Object> notReady(Actor actor) {
        var fixture = fixture(actor, "not-ready", 1);
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        var stock = new StockService(client, callsigns, operations, new com.bi1kbu.qsl.audit.AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(client), new com.bi1kbu.qsl.application.ApplicationReservations(client));
        expectStatus(503, () -> await(stock.summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst())));
        return evidence(fixture, "inventoryStatus", 503, "returnedZero", false);
    }

    private Map<String, Object> softDeleteRelease(Actor actor) {
        var fixture = fixture(actor, "soft-delete", 2);
        var services = services(client);
        var qso = qso(fixture);
        var command = command(fixture, qso);
        var card = await(services.cards().create(actor, fixture.callsignId(), command));
        var deleted = await(services.cards().softDelete(actor, fixture.callsignId(), card.cardId(),
            new CardModels.ChangeCard(card.version())));
        ensure(deleted.deleted() && !deleted.released(), "删除错误地释放了卡片");
        var afterDelete = await(services.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst()));
        ensure(afterDelete.occupied() == 1 && afterDelete.available() == 1,
            "删除卡片未纳入库存计数");
        expectStatus(409, () -> await(services.cards().create(actor, fixture.callsignId(), command(fixture, qso))));
        var released = await(services.cards().release(actor, fixture.callsignId(), card.cardId(),
            new CardModels.ChangeCard(deleted.version())));
        var retried = await(services.cards().release(actor, fixture.callsignId(), card.cardId(),
            new CardModels.ChangeCard(deleted.version())));
        ensure(released.version().equals(retried.version()) && count(qso.getMetadata().getName()) == 0,
            "重复释放改变了版本或没有清除当前关联");
        var afterRelease = await(services.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst()));
        ensure(afterRelease.occupied() == 0 && afterRelease.available() == 2,
            "释放后库存没有按派生计数恢复");
        var replacement = await(services.cards().create(actor, fixture.callsignId(), command(fixture, qso)));
        ensure(!replacement.cardId().equals(card.cardId()) && count(qso.getMetadata().getName()) == 1,
            "释放后未能建立唯一的新卡片关联");
        return evidence(fixture, "deletedCardId", card.cardId(), "replacementCardId", replacement.cardId(),
            "occupiedAfterDelete", afterDelete.occupied(), "occupiedAfterRelease", afterRelease.occupied(),
            "releaseRetrySameVersion", true);
    }

    private Map<String, Object> independentSnapshots(Actor actor) {
        var fixture = fixture(actor, "snapshot", 10);
        var services = services(client);
        var qso = qso(fixture);
        var command = command(fixture, qso);
        var original = await(services.cards().create(actor, fixture.callsignId(), command));
        var before = qso.getSpec();
        var f = before.fields();
        var changedFields = new QsoFields(f.qsoDate(), f.timeOn(), f.stationCallsign(), f.call(),
            f.mode(), f.band(), f.freq(), "快照之后更正的地点", f.myGridsquare(), f.qth(),
            f.address(), f.gridsquare(),
            f.callSubject(), f.myRig(), f.myAntenna(), f.myFeedline(), f.txPwr(),
            f.rig(), f.antenna(), f.feedline(), f.rxPwr());
        qso.setSpec(new Qso.Spec(before.callsignId(), before.activityId(), changedFields,
            before.createdBy(), before.createdAt(), actor.username(), Instant.now()));
        await(client.update(qso));
        var design = await(client.get(CardDesign.class, fixture.designId()));
        var oldDesign = design.getSpec();
        design.setSpec(new CardDesign.Spec(oldDesign.callsignId(), "快照之后修改的卡款", new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, false, 1L, 100L,
            oldDesign.createdBy(), oldDesign.createdAt(), actor.username(), Instant.now()));
        await(client.update(design));
        var persisted = await(services.cards().get(actor, fixture.callsignId(), original.cardId()));
        var retried = await(services.cards().create(actor, fixture.callsignId(), command));
        ensure(original.equals(persisted) && original.equals(retried),
            "QSO 或卡款更正改变了旧卡片快照或相同请求重试结果");
        return evidence(fixture, "cardId", original.cardId(), "qsoId", qso.getMetadata().getName(),
            "snapshotMyCity", persisted.qsoSnapshots().getFirst().myCity(),
            "snapshotDesignName", persisted.designName(), "retrySameSnapshot", true);
    }

    private Map<String, Object> negativeInventory(Actor actor) {
        var fixture = fixture(actor, "negative", 1);
        // Internal fixture deliberately exceeds the baseline; normal APIs do not permit this.
        await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        await(client.create(rawCard(fixture, List.of(qso(fixture)))));
        var services = services(client);
        var inventory = await(services.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst()));
        ensure(inventory.anomaly() && inventory.occupied() == 2 && inventory.available() == -1,
            "负库存没有被完整展示为异常");
        var another = qso(fixture);
        expectStatus(409, () -> await(services.cards().create(actor, fixture.callsignId(), command(fixture, another))));
        ensure(count(another.getMetadata().getName()) == 0, "负库存批次仍允许继续建卡");
        return evidence(fixture, "occupied", inventory.occupied(), "available", inventory.available(),
            "anomaly", inventory.anomaly(), "nextCreateStatus", 409);
    }

    private Map<String, Object> failedCreate(Actor actor, Fault fault) {
        var fixture = fixture(actor, "create-" + fault.name().toLowerCase(), 2);
        var qso = qso(fixture);
        var command = command(fixture, qso);
        String cardId = RequestIdentity.name("card", fixture.callsignId() + ":" + actor.username(), command.requestId());
        var services = services(failingClient("create", fault));
        expectStatus(503, () -> await(services.cards().create(actor, fixture.callsignId(), command)));
        expectStatus(503, () -> await(services.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst())));
        boolean persisted = await(client.fetch(Card.class, cardId).hasElement());
        ensure(persisted == (fault == Fault.AFTER_COMMIT), "建卡故障点与实际数据库结果不一致");
        if (persisted) {
            ensure(await(services.cards().get(actor, fixture.callsignId(), cardId)).cardId().equals(cardId),
                "索引操作暂停时直接 ID 回读不可用");
        } else {
            expectStatus(404, () -> await(services.cards().get(actor, fixture.callsignId(), cardId)));
        }
        // This resets service state only. The external harness separately restarts the actual Halo container.
        var recovered = services(client);
        var retry = await(recovered.cards().create(actor, fixture.callsignId(), command));
        var secondRetry = await(recovered.cards().create(actor, fixture.callsignId(), command));
        ensure(retry.cardId().equals(cardId) && retry.equals(secondRetry)
            && count(qso.getMetadata().getName()) == 1, "建卡故障后原请求重试产生重复卡片");
        return evidence(fixture, "fault", fault.name(), "cardId", cardId,
            "persistedAtFailure", persisted, "serviceStatus", 503, "inventoryPausedStatus", 503,
            "directReadStatus", persisted ? 200 : 404, "recovery", "fresh service state; not a process restart",
            "retryCurrentAssociations", 1);
    }

    private Map<String, Object> failedRelease(Actor actor, Fault fault) {
        var fixture = fixture(actor, "release-" + fault.name().toLowerCase(), 2);
        var qso = qso(fixture);
        var original = await(services(client).cards().create(actor, fixture.callsignId(), command(fixture, qso)));
        var release = new CardModels.ChangeCard(original.version());
        var services = services(failingClient("update", fault));
        expectStatus(503, () -> await(services.cards().release(actor, fixture.callsignId(), original.cardId(), release)));
        expectStatus(503, () -> await(services.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst())));
        var persisted = await(services.cards().get(actor, fixture.callsignId(), original.cardId()));
        ensure(persisted.released() == (fault == Fault.AFTER_COMMIT), "释放故障点与直接 ID 回读结果不一致");
        var recovered = services(client);
        var retry = await(recovered.cards().release(actor, fixture.callsignId(), original.cardId(), release));
        var secondRetry = await(recovered.cards().release(actor, fixture.callsignId(), original.cardId(), release));
        var inventory = await(recovered.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst()));
        ensure(retry.released() && retry.equals(secondRetry) && count(qso.getMetadata().getName()) == 0
            && inventory.occupied() == 0 && inventory.available() == 2,
            "释放故障后原请求重试未一次性释放关联和库存");
        return evidence(fixture, "fault", fault.name(), "cardId", original.cardId(),
            "releasedAtFailure", persisted.released(), "serviceStatus", 503,
            "inventoryPausedStatus", 503, "directReadStatus", 200,
            "recovery", "fresh service state; not a process restart", "retryOccupied", inventory.occupied());
    }

    private ReactiveExtensionClient failingClient(String writeMethod, Fault fault) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = method.getName().equals(writeMethod) && args != null
                    && args.length == 1 && args[0] instanceof Card && armed.compareAndSet(true, false);
                if (intercept && fault == Fault.BEFORE_WRITE) {
                    return Mono.error(new IllegalStateException("M0 probe: failure before Card DB write"));
                }
                Object result;
                try {
                    result = method.invoke(client, args);
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
                if (intercept) {
                    return ((Mono<?>) result).flatMap(saved -> Mono.error(
                        new IllegalStateException("M0 probe: acknowledgement lost after actual Card commit")));
                }
                return result;
            });
    }

    private Fixture fixture(Actor actor, String name, long available) {
        var instance = await(callsigns.create(actor, new ApiModels.CreateInstance(requestId(),
            "M0-PROBE-" + name)));
        var services = services(client);
        var design = await(services.stock().createDesign(actor, instance.callsignId(),
            new StockModels.CreateDesign(requestId(), "M0 平台探针卡款", null, new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, 1L, available)));

        return new Fixture(actor, instance.callsignId(), design.cardDesignId());
    }

    private Qso qso(Fixture fixture) {
        var created = await(qsoService().create(fixture.actor(), fixture.callsignId(),
            new ApiModels.CreateQso(requestId(), "2026-10-18", "12:00", "M0-PROBE", "BG4ABC",
                "SSB", "20m", "14.25", "北京", null, null, "探针原始邮寄地址", null,
            null, null, null, null, null, null, null, null, null, null)));
        return await(client.get(Qso.class, created.qsoId()));
    }

    private Card rawCard(Fixture fixture, List<Qso> qsos) {
        var card = new Card();
        Instant now = Instant.now();
        card.setMetadata(RequestIdentity.metadata("m0-probe-card-" + UUID.randomUUID()));
        card.setSpec(new Card.Spec(fixture.callsignId(), fixture.designId(),
            "M0 平台探针卡款", qsos.stream().map(qso -> new Card.QsoSnapshot(qso.getMetadata().getName(),
                qso.getSpec().activityId(), qso.getSpec().fields(), null)).toList(), Card.Stage.CREATION,
            false, false, null, null, fixture.actor().username(), now, fixture.actor().username(), now));
        return card;
    }

    private Services services(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var stock = new StockService(target, callsigns, operations, new com.bi1kbu.qsl.audit.AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(target), new com.bi1kbu.qsl.application.ApplicationReservations(target));
        return new Services(stock, new CardService(target, callsigns, stock, operations,
            new com.bi1kbu.qsl.audit.AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(target), com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty()));
    }

    private static CardModels.CreateCard command(Fixture fixture, Qso qso) {
        return new CardModels.CreateCard(requestId(), fixture.designId(), List.of(qso.getMetadata().getName()));
    }

    private long count(String qsoId) {
        return await(client.countBy(Card.class,
            ListOptions.builder().andQuery(equal("spec.currentQsoIds", qsoId)).build()));
    }

    private static <T> T await(Mono<T> operation) {
        T result = operation.block(WAIT);
        if (result == null) {
            throw new IllegalStateException("平台探针操作未返回预期结果");
        }
        return result;
    }

    private static <T extends RuntimeException> T expect(Class<T> type, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            if (type.isInstance(error)) {
                return type.cast(error);
            }
            throw new IllegalStateException("预期 " + type.getName() + "，实际 " + error.getClass().getName(), error);
        }
        throw new IllegalStateException("预期抛出 " + type.getName() + "，操作却成功");
    }

    private static void expectStatus(int status, Runnable action) {
        var error = expect(ResponseStatusException.class, action);
        ensure(error.getStatusCode().value() == status,
            "预期 HTTP " + status + "，实际 " + error.getStatusCode().value() + "：" + error.getReason());
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static Map<String, Object> evidence(Fixture fixture, Object... values) {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("callsignId", fixture.callsignId());
        evidence.put("cardDesignId", fixture.designId());
        for (int i = 0; i < values.length; i += 2) {
            evidence.put((String) values[i], values[i + 1]);
        }
        return Map.copyOf(evidence);
    }

    private static String requestId() {
        return UUID.randomUUID().toString();
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object body) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    private enum Fault { BEFORE_WRITE, AFTER_COMMIT }

    private record Fixture(Actor actor, String callsignId, String designId) { }

    private record Services(StockService stock, CardService cards) { }

    public record Check(String name, boolean passed, Instant startedAt, Instant finishedAt,
                        Map<String, Object> evidence, String errorType, String errorMessage) { }

    public record Report(String runId, String scope, String executedBy, Instant startedAt,
                         Instant finishedAt, boolean passed, List<Check> checks) { }

    private static final class Run {
        private final String id;
        private final Instant startedAt;
        private final Actor actor;
        private final List<Check> checks = new ArrayList<>();

        private Run(String id, Instant startedAt, Actor actor) {
            this.id = id;
            this.startedAt = startedAt;
            this.actor = actor;
        }

        private Report report(boolean passed, Instant finishedAt) {
            return new Report(id, "Halo 2.23.2 single-instance real Extension probe; service restart is simulated",
                actor.username(), startedAt, finishedAt, passed, List.copyOf(checks));
        }
    }

    private static final class ProbeFailure extends RuntimeException {
        private final Report report;

        private ProbeFailure(Report report, RuntimeException cause) {
            super("M0 卡片平台探针失败：" + report.checks().getLast().name(), cause);
            this.report = report;
        }
    }
}
