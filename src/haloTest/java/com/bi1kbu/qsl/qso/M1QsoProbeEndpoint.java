package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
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
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Real Halo edit and audit checks, packaged only in the explicit halo-test artifact. */
@Component
public class M1QsoProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M1QsoProbeEndpoint(AccessControl access, ReactiveExtensionClient client, CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslqsoprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "QSO 平台探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure -> json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前进程尚无 QSO 探针结果"))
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
        check(checks, started, "profile-concurrent-cas-and-create-replay", () -> profileConcurrency(actor));
        check(checks, started, "profile-pending-audit-recovery", () -> profileAuditFailure(actor));
        check(checks, started, "default-activity-audit-failure-resumes-original-create", () -> defaultActivityFailure(actor));
        check(checks, started, "concurrent-edit-cas-and-create-replay", () -> concurrentEdit(actor));
        check(checks, started, "qso-edit-keeps-card-snapshots-independent", () -> snapshots(actor));
        check(checks, started, "legacy-first-edit-preserves-original-command", () -> legacy(actor));
        for (boolean afterCommit : new boolean[] {false, true}) {
            String timing = afterCommit ? "after-commit" : "before-write";
            check(checks, started, "qso-audit-" + timing, () -> auditFailure(actor, afterCommit));
            check(checks, started, "qso-ack-" + timing, () -> acknowledgement(actor, afterCommit));
            check(checks, started, "qso-write-" + timing, () -> businessFailure(actor, afterCommit));
        }
        check(checks, started, "restart-pending-qso-fixture", () -> restartFixture(actor));
        check(checks, started, "restart-incomplete-instance-fixture", () -> incompleteInstanceFixture(actor));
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

    private Map<String, Object> profileConcurrency(Actor actor) {
        var command = new ApiModels.CreateInstance(key(), "TEST-M101-PROFILE");
        var original = await(callsigns.create(actor, command));
        var stale = await(client.get(CallsignInstance.class, original.callsignId()));
        var gate = Sinks.<Void>one();
        var fetches = new AtomicInteger();
        var target = proxy((method, args, result) -> {
            if (method.equals("fetch") && args[0] == CallsignInstance.class && args[1].equals(original.callsignId())) {
                return ((Mono<?>) result).flatMap(value -> {
                    int arrived = fetches.incrementAndGet();
                    if (arrived == 2) gate.tryEmitEmpty();
                    return arrived <= 2 ? gate.asMono().thenReturn(value) : Mono.just(value);
                });
            }
            return result;
        });
        var results = await(Mono.zip(
            callsignService(target).editProfile(actor, original.callsignId(),
                profile(original.version(), "TEST-M101-CHANGED", "地址 A")).materialize(),
            callsignService(target).editProfile(actor, original.callsignId(),
                profile(original.version(), "TEST-M101-CHANGED", "地址 B")).materialize()));
        var signals = List.of(results.getT1(), results.getT2());
        ensure(signals.stream().filter(signal -> signal.isOnNext()).count() == 1, "同版本基本资料编辑应只有一个成功");
        var failure = signals.stream().filter(signal -> signal.isOnError()).findFirst().orElseThrow().getThrowable();
        ensure(failure instanceof ResponseStatusException status && status.getStatusCode().value() == 409,
            "基本资料并发编辑未返回版本冲突");
        var current = await(callsigns.get(actor, original.callsignId()));
        ensure(current.defaultActivity().equals(original.defaultActivity()) && current.createdAt().equals(original.createdAt()),
            "基本资料更正改变了稳定活动或创建信息");
        ensure(await(callsigns.create(actor, command)).equals(current), "原实例创建请求覆盖了修改后的资料");
        expect(OptimisticLockingFailureException.class, () -> await(client.update(stale)));
        return Map.of("callsignId", current.callsignId(), "successes", 1, "conflicts", 1,
            "originalCreateReturnsCurrent", true, "defaultActivityUnchanged", true);
    }

    private Map<String, Object> profileAuditFailure(Actor actor) {
        var original = await(callsigns.create(actor, new ApiModels.CreateInstance(key(), "TEST-M101-PENDING")));
        var failing = callsignService(failing(value -> value instanceof DailyAudit, false));
        expectStatus(503, () -> await(failing.editProfile(actor, original.callsignId(),
            profile(original.version(), original.callsign(), "已保存但待补审计的地址"))));
        var before = await(failing.get(actor, original.callsignId()));
        var pending = await(client.get(CallsignInstance.class, original.callsignId())).getPendingAudit();
        ensure(before.auditPending() && pending != null, "资料已保存但缺少待补项");
        var repaired = await(callsigns.retryAudit(actor, original.callsignId()));
        ensure(!repaired.auditPending() && repaired.profile().equals(before.profile())
            && repaired.updatedAt().equals(before.updatedAt()) && repaired.updatedBy().equals(before.updatedBy()),
            "基本资料补记改变了业务信息");
        ensure(await(callsigns.retryAudit(actor, original.callsignId())).equals(repaired), "基本资料重复补记改变了版本");
        var entries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(pending.occurredAt()))).stream().filter(event -> event.id().equals(pending.id())).toList();
        ensure(entries.size() == 1 && entries.getFirst().recordedAt() != null && entries.getFirst().withRecordedAt(null).equals(pending.withRecordedAt(null)), "基本资料补记重复或替换了原事件");
        return Map.of("callsignId", original.callsignId(), "pendingDiscovered", true,
            "eventId", pending.id(), "eventsAfterRetry", 1, "businessTimeUnchanged", true);
    }

    private Map<String, Object> defaultActivityFailure(Actor actor) {
        var command = new ApiModels.CreateInstance(key(), "TEST-M101-ACTIVITY");
        String id = RequestIdentity.name("instance", actor.username(), command.requestId());
        String activityId = "default-" + id;
        var failing = callsignService(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(activityId)), false));
        expectStatus(503, () -> await(failing.create(actor, command)));
        var activity = await(client.get(Activity.class, activityId));
        var pending = activity.getPendingAudit();
        ensure(pending != null && !await(client.get(CallsignInstance.class, id)).getSpec().ready(),
            "默认活动待补时实例错误进入可用状态");
        expectStatus(409, () -> await(failing.requireAccessible(actor, id)));
        var recovered = await(callsigns.create(actor, command));
        ensure(recovered.callsignId().equals(id) && recovered.defaultActivity().activityId().equals(activityId),
            "原创建重试改变了实例或默认活动 ID");
        ensure(await(callsigns.create(actor, command)).equals(recovered), "重复创建请求改变已恢复对象");
        long activityCount = await(client.countBy(Activity.class, ListOptions.builder()
            .andQuery(equal("spec.callsignId", id)).build()));
        ensure(activityCount == 1 && await(client.get(Activity.class, activityId)).getPendingAudit() == null,
            "默认活动重复或补记未完成");
        var entries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(pending.occurredAt()))).stream().filter(event -> event.id().equals(pending.id())).toList();
        ensure(entries.size() == 1 && entries.getFirst().recordedAt() != null && entries.getFirst().withRecordedAt(null).equals(pending.withRecordedAt(null)), "默认活动恢复重复或替换了原事件");
        return Map.of("callsignId", id, "activityId", activityId, "activityCount", activityCount,
            "originalCreateResumed", true, "eventsAfterRetry", 1);
    }

    private CallsignService callsignService(ReactiveExtensionClient target) {
        var operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new CallsignService(target, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), operations, access);
    }

    private static ApiModels.EditProfile profile(Long version, String callsign, String address) {
        return new ApiModels.EditProfile(version, callsign, "OM89", null, address, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private Map<String, Object> concurrentEdit(Actor actor) {
        var fixture = fixture(actor);
        var original = await(service(client).create(actor, fixture.callsignId(), fixture.input()));
        var stale = await(client.get(Qso.class, original.qsoId()));
        var gate = Sinks.<Void>one();
        var fetches = new AtomicInteger();
        var target = proxy((method, args, result) -> {
            if (method.equals("fetch") && args[0] == Qso.class && args[1].equals(original.qsoId())) {
                return ((Mono<?>) result).flatMap(value -> {
                    int arrived = fetches.incrementAndGet();
                    if (arrived == 2) gate.tryEmitEmpty();
                    return arrived <= 2 ? gate.asMono().thenReturn(value) : Mono.just(value);
                });
            }
            return result;
        });
        var results = await(Mono.zip(
            service(target).edit(actor, fixture.callsignId(), original.qsoId(),
                edit(original.version(), "BG4AAA")).materialize(),
            service(target).edit(actor, fixture.callsignId(), original.qsoId(),
                edit(original.version(), "BG4BBB")).materialize()));
        var signals = List.of(results.getT1(), results.getT2());
        ensure(signals.stream().filter(signal -> signal.isOnNext()).count() == 1, "同版本编辑应只有一个成功");
        var failed = signals.stream().filter(signal -> signal.isOnError()).findFirst().orElseThrow().getThrowable();
        ensure(failed instanceof ResponseStatusException status && status.getStatusCode().value() == 409,
            "并发编辑失败应返回版本冲突");
        var current = await(service(client).get(actor, fixture.callsignId(), original.qsoId()));
        ensure(current.version() > original.version() && !current.auditPending(), "成功编辑未完成审计或版本未前进");
        ensure(await(service(client).create(actor, fixture.callsignId(), fixture.input())).equals(current),
            "重放原创建覆盖了已编辑记录");
        var noChange = edit(current.version(), current.call());
        ensure(await(service(client).edit(actor, fixture.callsignId(), original.qsoId(), noChange)).equals(current),
            "无变化保存改变了业务状态或版本");
        expect(OptimisticLockingFailureException.class, () -> await(client.update(stale)));
        ensure(events(current).stream().filter(event -> event.action().equals("MANUAL_UPDATE")).count() == 1,
            "并发编辑重复或丢失了字段审计");
        return evidence(current, "successes", 1, "conflicts", 1, "originalCreateReturnsCurrent", true,
            "unchangedSavePreservesVersion", true, "actualHaloStaleVersionRejected", true);
    }

    private Map<String, Object> snapshots(Actor actor) {
        var fixture = fixture(actor);
        var qsos = service(client);
        var original = await(qsos.create(actor, fixture.callsignId(), fixture.input()));
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var stock = new StockService(client, callsigns, operations, new com.bi1kbu.qsl.audit.AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(client), new com.bi1kbu.qsl.application.ApplicationReservations(client));
        var cards = new CardService(client, callsigns, stock, operations, new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(client), com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty());
        var design = await(stock.createDesign(actor, fixture.callsignId(), new StockModels.CreateDesign(key(), "M1 快照卡款", null, new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, 1L, 2L)));

        var card = await(cards.create(actor, fixture.callsignId(),
            new CardModels.CreateCard(key(), design.cardDesignId(), List.of(original.qsoId()))));
        var before = await(client.get(Card.class, card.cardId()));
        var edited = await(qsos.edit(actor, fixture.callsignId(), original.qsoId(), edit(original.version(), "BG4NEW")));
        var after = await(client.get(Card.class, card.cardId()));
        ensure(before.getSpec().equals(after.getSpec())
            && before.getMetadata().getVersion().equals(after.getMetadata().getVersion()),
            "QSO 编辑修改了已有卡片的快照、状态或版本");
        await(cards.release(actor, fixture.callsignId(), card.cardId(), new CardModels.ChangeCard(card.version())));
        var next = await(cards.create(actor, fixture.callsignId(),
            new CardModels.CreateCard(key(), design.cardDesignId(), List.of(original.qsoId()))));
        ensure(next.qsoSnapshots().getFirst().call().equals(edited.call())
            && card.qsoSnapshots().getFirst().call().equals(original.call()), "新旧卡片未分别保留各自创建时的 QSO");
        return evidence(edited, "oldCardId", card.cardId(), "newCardId", next.cardId(),
            "oldSnapshotUnchanged", true, "newSnapshotUsesCurrentQso", true);
    }

    private Map<String, Object> legacy(Actor actor) {
        var fixture = fixture(actor);
        String id = RequestIdentity.name("qso", fixture.callsignId() + ":" + actor.username(), fixture.input().requestId());
        Instant createdAt = Instant.parse("2026-10-18T00:00:00Z");
        var legacy = new Qso();
        legacy.setMetadata(RequestIdentity.metadata(id));
        legacy.setSpec(new Qso.Spec(fixture.callsignId(), fixture.activityId(), QsoInput.validate(fixture.input()),
            actor.username(), createdAt, actor.username(), createdAt));
        var saved = await(client.create(legacy));
        var edited = await(service(client).edit(actor, fixture.callsignId(), id,
            edit(saved.getMetadata().getVersion(), "BG4LEG")));
        ensure(await(service(client).create(actor, fixture.callsignId(), fixture.input())).equals(edited),
            "旧记录首次编辑后原请求不能识别");
        ensure(edited.createdAt().equals(createdAt), "旧记录创建时间被重写");
        ensure(events(edited).size() == 1 && events(edited).getFirst().action().equals("MANUAL_UPDATE"),
            "旧记录更正伪造了历史创建审计");
        return evidence(edited, "legacyCreateAuditInvented", false, "originalCreateReturnsCurrent", true);
    }

    private Map<String, Object> auditFailure(Actor actor, boolean afterCommit) {
        var fixture = fixture(actor);
        var failing = service(failing(value -> value instanceof DailyAudit, afterCommit));
        expectStatus(503, () -> await(failing.create(actor, fixture.callsignId(), fixture.input())));
        String id = id(fixture);
        var before = await(failing.get(actor, fixture.callsignId(), id));
        ensure(before.auditPending(), "审计写入失败后缺少持久待补项");
        var pending = await(client.get(Qso.class, id)).getPendingAudit();
        ensure(events(before).size() == (afterCommit ? 1 : 0), "审计失败注入点与持久结果不一致");
        var page = await(failing.pending(actor, fixture.callsignId(), 1, 20));
        ensure(page.total() == 1 && page.items().equals(List.of(before)), "待补索引未找回 QSO");
        expectStatus(409, () -> await(failing.edit(actor, fixture.callsignId(), id, edit(before.version(), "BG4OTHER"))));
        var repaired = await(service(client).retryAudit(actor, fixture.callsignId(), id));
        ensure(!repaired.auditPending() && repaired.updatedAt().equals(before.updatedAt())
            && repaired.updatedBy().equals(before.updatedBy()), "补记改变了原业务信息");
        ensure(events(repaired).stream().map(event -> event.withRecordedAt(null)).toList().equals(List.of(pending.withRecordedAt(null))), "补记未保留原事件或产生重复");
        ensure(await(service(client).retryAudit(actor, fixture.callsignId(), id)).equals(repaired), "重复补记改变了记录");
        return evidence(repaired, "afterCommit", afterCommit, "pendingDiscovered", true, "eventsAfterRetry", 1);
    }

    private Map<String, Object> acknowledgement(Actor actor, boolean afterCommit) {
        var fixture = fixture(actor);
        var failing = service(failing(value -> value instanceof Qso qso && qso.getPendingAudit() == null, afterCommit));
        expectStatus(503, () -> await(failing.create(actor, fixture.callsignId(), fixture.input())));
        var before = await(failing.get(actor, fixture.callsignId(), id(fixture)));
        ensure(before.auditPending() != afterCommit, "ACK 失败的持久待补状态与故障点不符");
        expectStatus(503, () -> await(failing.pending(actor, fixture.callsignId(), 1, 20)));
        var repaired = await(service(client).retryAudit(actor, fixture.callsignId(), before.qsoId()));
        ensure(!repaired.auditPending() && repaired.createdAt().equals(before.createdAt())
            && repaired.updatedAt().equals(before.updatedAt()), "ACK 恢复改变业务时间");
        ensure(events(repaired).size() == 1, "ACK 恢复重复了日审计事件");
        return evidence(repaired, "afterCommit", afterCommit, "indexUsePausedAfterFailure", true, "eventsAfterRetry", 1);
    }

    private Map<String, Object> businessFailure(Actor actor, boolean afterCommit) {
        var fixture = fixture(actor);
        var failing = service(failing(value -> value instanceof Qso, afterCommit));
        expectStatus(503, () -> await(failing.create(actor, fixture.callsignId(), fixture.input())));
        boolean exists = await(client.fetch(Qso.class, id(fixture)).hasElement());
        ensure(exists == afterCommit, "业务写入失败的持久结果与注入点不符");
        expectStatus(503, () -> await(failing.list(actor, fixture.callsignId(), 1, 20)));
        if (afterCommit) {
            var before = await(failing.get(actor, fixture.callsignId(), id(fixture)));
            ensure(before.auditPending(), "业务已提交但丢回执时丢失待补项");
            var recovered = await(service(client).create(actor, fixture.callsignId(), fixture.input()));
            ensure(recovered.createdAt().equals(before.createdAt()) && !recovered.auditPending(), "原创建重试未恢复已保存记录");
            return evidence(recovered, "afterCommit", true, "indexUsePausedAfterFailure", true, "recordsCreated", 1);
        }
        return Map.of("callsignId", fixture.callsignId(), "qsoId", id(fixture), "afterCommit", false,
            "indexUsePausedAfterFailure", true, "recordsCreated", 0);
    }

    private Map<String, Object> restartFixture(Actor actor) {
        var fixture = fixture(actor);
        var failing = service(failing(value -> value instanceof DailyAudit, false));
        expectStatus(503, () -> await(failing.create(actor, fixture.callsignId(), fixture.input())));
        var current = await(failing.get(actor, fixture.callsignId(), id(fixture)));
        var pending = await(client.get(Qso.class, current.qsoId())).getPendingAudit();
        ensure(pending != null && events(current).isEmpty(), "重启待补样本未正确留存");
        return evidence(current, "version", current.version(), "eventId", pending.id(),
            "eventDate", AuditWriter.dayOf(pending.occurredAt()).toString(),
            "createdBy", current.createdBy(), "createdAt", current.createdAt().toString(),
            "updatedBy", current.updatedBy(), "updatedAt", current.updatedAt().toString(),
            "pendingLeftForActualRestart", true);
    }

    private Map<String, Object> incompleteInstanceFixture(Actor administrator) {
        // The superuser-only probe deliberately creates an owner fixture for ordinary HTTP/UI recovery checks.
        var owner = new Actor("m701-probe-owner", false, true, true);
        var command = new ApiModels.CreateInstance(key(), "TEST-M101-INCOMPLETE");
        String id = RequestIdentity.name("instance", owner.username(), command.requestId());
        String activityId = "default-" + id;
        var failing = callsignService(failing(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(activityId)), false));
        expectStatus(503, () -> await(failing.create(owner, command)));
        var instance = await(client.get(CallsignInstance.class, id));
        var activity = await(client.get(Activity.class, activityId));
        var pending = activity.getPendingAudit();
        ensure(!instance.getSpec().ready() && pending != null, "未完成实例及默认活动待补事件未正确留存");
        ensure(pending.actor().equals(owner.username()) && pending.occurredAt().equals(instance.getSpec().createdAt()),
            "默认活动事件未保留原创建身份和时间");
        var incomplete = new ApiModels.IncompleteInstance(id, instance.getSpec().callsign(),
            instance.getSpec().ownerUsername(), instance.getSpec().createdAt());
        var ownerList = await(callsigns.list(owner));
        ensure(ownerList.incompleteItems().contains(incomplete)
            && ownerList.items().stream().noneMatch(item -> item.callsignId().equals(id)),
            "未完成实例未正确分入恢复列表或泄漏到可用实例选择器");
        ensure(await(callsigns.list(administrator)).incompleteItems().contains(incomplete),
            "超管无法发现未完成实例");
        ensure(await(callsigns.list(new Actor("m701-probe-target", false, true, true))).incompleteItems().stream()
            .noneMatch(item -> item.callsignId().equals(id)), "未完成实例泄漏给其他所有者");
        expectStatus(403, () -> await(callsigns.complete(new Actor("m701-probe-target", false, true, true), id)));
        expectStatus(409, () -> await(callsigns.requireAccessible(owner, id)));
        var entries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(pending.occurredAt())));
        ensure(entries.stream().noneMatch(event -> event.id().equals(pending.id())), "待补事件已被提前完成");
        return Map.of("callsignId", id, "defaultActivityId", activityId, "ownerUsername", owner.username(),
            "createdBy", instance.getSpec().createdBy(), "createdAt", instance.getSpec().createdAt().toString(),
            "eventId", pending.id(), "eventDate", AuditWriter.dayOf(pending.occurredAt()).toString(),
            "instanceCreateEventId", id + ":create", "pendingLeftForActualRestart", true);
    }

    private Fixture fixture(Actor actor) {
        var instance = await(callsigns.create(actor, new ApiModels.CreateInstance(key(), "TEST-M101")));
        return new Fixture(actor, instance.callsignId(), instance.defaultActivity().activityId(),
            input(key(), "BG4ABC"));
    }

    private QsoService service(ReactiveExtensionClient target) {
        var operations = new QsoOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new QsoService(target, callsigns, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), operations,
            QsoProbeSupport.createReferences(target, access),
            com.bi1kbu.qsl.qso.QsoProbeSupport.createActivities(target, callsigns));
    }

    private ReactiveExtensionClient failing(Predicate<Object> match, boolean afterCommit) {
        var fail = new AtomicBoolean(true);
        return proxy((method, args, result) -> {
            if ((method.equals("create") || method.equals("update")) && match.test(args[0]) && fail.getAndSet(false)) {
                var failure = Mono.error(new IllegalStateException("M1 injected " + (afterCommit ? "after commit" : "before write")));
                return afterCommit ? ((Mono<?>) result).then(failure) : failure;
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

    private List<AuditEvent> events(ApiModels.QsoView qso) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(qso.updatedAt()))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(qso.qsoId())).toList()));
    }

    private static ApiModels.CreateQso input(String requestId, String call) {
        return new ApiModels.CreateQso(requestId, "2026-10-18", "00:00", "TEST-M101/P", call,
            "SSB", "20m", "14.25", "北京", null, null, "M1 测试通信地址", null,
            null, null, null, null, null, null, null, null, null, null);
    }

    private static ApiModels.EditQso edit(Long version, String call) {
        var fields = input(key(), call);
        return new ApiModels.EditQso(version, fields.qsoDate(), fields.timeOn(), fields.stationCallsign(),
            fields.call(), fields.mode(), fields.band(), fields.freq(), fields.myCity(), fields.myGridsquare(),
            fields.qth(), fields.address(), fields.gridsquare(),
            fields.callSubject(), fields.myRig(), fields.myAntenna(), fields.myFeedline(), fields.txPwr(),
            fields.rig(), fields.antenna(), fields.feedline(), fields.rxPwr());
    }

    private static String id(Fixture fixture) {
        return RequestIdentity.name("qso", fixture.callsignId() + ":" + fixture.actor().username(), fixture.input().requestId());
    }

    private static Map<String, Object> evidence(ApiModels.QsoView qso, Object... extra) {
        var result = new LinkedHashMap<String, Object>();
        result.put("callsignId", qso.callsignId());
        result.put("qsoId", qso.qsoId());
        for (int i = 0; i < extra.length; i += 2) result.put((String) extra[i], extra[i + 1]);
        return result;
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static void expectStatus(int expected, Runnable action) {
        var error = expect(ResponseStatusException.class, action);
        ensure(error.getStatusCode().value() == expected, "预期 HTTP " + expected + "，实际 " + error.getStatusCode());
    }

    private static <T extends RuntimeException> T expect(Class<T> expected, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            if (expected.isInstance(error)) return expected.cast(error);
            throw error;
        }
        throw new IllegalStateException("预期异常未发生：" + expected.getSimpleName());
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

    private interface Intercept {
        Object apply(String method, Object[] args, Object result);
    }

    private record Fixture(Actor actor, String callsignId, String activityId, ApiModels.CreateQso input) {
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
