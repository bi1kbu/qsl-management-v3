package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditProbeSupport;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoProbeSupport;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Duration;
import java.time.Instant;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Explicit test-JAR checks against fresh 8091 fixtures and real Halo Extension storage. */
@Component
public class M5ReceivedLinksProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M5ReceivedLinksProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                        CallsignService callsigns, QsoService qsos) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.qsos = qsos;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm5receivedlinksprobe.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator(request).flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "来物关联探针正在执行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report));
            }))
            .GET("/result", request -> administrator(request).flatMap(actor -> {
                var report = lastReport;
                return report == null ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无来物关联探针结果"))
                    : json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report);
            })).build();
    }

    private Mono<Actor> administrator(ServerRequest request) {
        if (request.uri().getPort() != 8091 && request.uri().getPort() != 8092) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在8091/8092测试实例可用"));
        }
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "来物关联探针仅允许超级管理员执行和查看")));
    }

    private Report verify(Actor actor) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        check(checks, "overlapping-received-unique-multi-index", () -> uniqueMultiIndex(actor));
        check(checks, "link-unlink-and-history-real-schema-roundtrip", () -> schemaRoundtrip(actor));
        check(checks, "direct-received-source-and-legacy-schema-roundtrip", () -> sourceSchema(actor));
        for (var fault : Fault.values()) {
            check(checks, "link-write-" + fault.name().toLowerCase(), () -> failedWrite(actor, false, fault));
            check(checks, "unlink-write-" + fault.name().toLowerCase(), () -> failedWrite(actor, true, fault));
            check(checks, "qsl-reply-create-" + fault.name().toLowerCase(), () -> failedReply(actor, false, fault, false));
            check(checks, "eyeball-reply-create-" + fault.name().toLowerCase(), () -> failedReply(actor, true, fault, false));
        }
        check(checks, "link-audit-acknowledgement-lost", () -> failedAudit(actor, false));
        check(checks, "unlink-audit-acknowledgement-lost", () -> failedAudit(actor, true));
        check(checks, "qsl-reply-audit-acknowledgement-lost", () -> failedReply(actor, false, Fault.AFTER_COMMIT, true));
        check(checks, "eyeball-reply-audit-acknowledgement-lost", () -> failedReply(actor, true, Fault.AFTER_COMMIT, true));
        check(checks, "link-release-concurrency", () -> linkRelease(actor));
        lastReport = new Report(UUID.randomUUID().toString(), started, Instant.now(),
            "Fresh BI1M504P fixtures; real Halo storage. Local service recreation is not an actual process restart.",
            checks.stream().allMatch(Check::passed), List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, String name, Supplier<Map<String, Object>> action) {
        try { checks.add(new Check(name, true, action.get(), null, null)); }
        catch (RuntimeException error) {
            checks.add(new Check(name, false, Map.of(), error.getClass().getName(),
                error instanceof ProbeFailure ? error.getMessage() : "Unexpected isolated Halo operation failure"));
        }
    }

    private Map<String, Object> uniqueMultiIndex(Actor actor) {
        var fixture = fixture(actor);
        String first = "m504p-received-" + UUID.randomUUID();
        String shared = "m504p-received-" + UUID.randomUUID();
        String last = "m504p-received-" + UUID.randomUUID();
        var a = raw(fixture, qso(fixture), List.of(first, shared));
        var b = raw(fixture, qso(fixture), List.of(shared, last));
        var pair = await(Mono.zip(client.create(a).materialize(), client.create(b).materialize()));
        var results = List.of(pair.getT1(), pair.getT2());
        ensure(results.stream().filter(Signal::hasValue).count() == 1
            && results.stream().filter(result -> result.getThrowable() instanceof DuplicateKeyException).count() == 1,
            "重叠来物的两张Card未产生恰好一次成功和一次真实唯一索引冲突");
        var winner = results.stream().filter(Signal::hasValue).findFirst().orElseThrow().get();
        var loser = winner.getMetadata().getName().equals(a.getMetadata().getName()) ? b : a;
        ensure(!await(client.fetch(Card.class, loser.getMetadata().getName()).hasElement()), "失败Card仍被保存");
        ensure(winner.currentReceivedIds().size() == 2 && count("currentReceivedIds", shared) == 1,
            "同一张Card的多个当前来物未完整进入唯一索引");
        var winnerIds = winner.currentReceivedIds();
        String free = loser.currentReceivedIds().stream().filter(id -> !winnerIds.contains(id))
            .findFirst().orElseThrow();
        ensure(count("currentReceivedIds", free) == 0, "失败Card留下部分来物索引");
        winner.setSpec(winner.getSpec().deletedBy(actor.username(), Instant.now()));
        winner = await(client.update(winner));
        ensure(count("currentReceivedIds", shared) == 1, "软删错误释放当前来物索引");
        var failed = loser;
        expect(DuplicateKeyException.class, () -> await(client.create(failed)));
        winner.setSpec(winner.getSpec().releasedBy(actor.username(), Instant.now()));
        winner = await(client.update(winner));
        ensure(count("currentReceivedIds", shared) == 0 && count("allReceivedIds", shared) == 1
            && winner.getReceivedLinks().size() == 2, "释放未清除当前索引或丢失历史来物关联");
        var replacement = await(client.create(loser));
        ensure(replacement.currentReceivedIds().size() == 2 && count("currentReceivedIds", shared) == 1
            && count("allReceivedIds", shared) == 2, "释放后新卡不能重新关联或历史索引不完整");
        return Map.of("realUniqueConflict", true, "failedPartialRelations", 0,
            "softDeletionRetainsCurrent", true, "releasedHistoryRecords", 2,
            "currentSharedAfterReplacement", 1, "historicalSharedCards", 2);
    }

    private Map<String, Object> schemaRoundtrip(Actor actor) {
        var fixture = fixture(actor);
        String current = "m504p-received-" + UUID.randomUUID();
        String historical = "m504p-received-" + UUID.randomUUID();
        var card = raw(fixture, qso(fixture), List.of(current, historical));
        var before = card.getReceivedLinks();
        var ended = before.get(1);
        var unlink = new Card.ReceivedUnlink(UUID.randomUUID().toString(), 7L,
            "人工纠错保留中文原文", actor.username(), Instant.now());
        card.setReceivedLinks(List.of(before.getFirst(), new Card.ReceivedLink(ended.requestId(),
            ended.receivedItemId(), ended.receivedNumber(), ended.cardVersion(), ended.receivedVersion(),
            ended.reason(), ended.actor(), ended.at(), unlink)));
        String source = JsonUtils.objectToJson(card);
        var tree = await(Mono.fromCallable(() -> JsonUtils.mapper().readTree(source)));
        ensure(!tree.path("receivedLinks").path(0).has("unlink"),
            "当前关联未省略不适用的解除对象，无法按Halo对象引用Schema保存");
        await(client.create(JsonUtils.jsonToObject(source, Card.class)));
        var loaded = await(client.get(Card.class, card.getMetadata().getName()));
        ensure(loaded.getReceivedLinks().equals(card.getReceivedLinks()) && loaded.getSpec().equals(card.getSpec())
            && loaded.currentReceivedIds().equals(java.util.Set.of(current)),
            "真实Schema或序列化改变原来物编号、版本、解除身份时间或Card快照");
        ensure(count("currentReceivedIds", current) == 1 && count("currentReceivedIds", historical) == 0
            && count("allReceivedIds", historical) == 1, "真实索引未区分当前和已解除关联");
        return Map.of("currentLinks", 1, "historicalLinks", 1, "optionalUnlinkOmittedAndReadsNull", true,
            "originalIdentityAndUtcTimes", true, "syntheticReceiptReferencesOnly", true);
    }

    private Map<String, Object> sourceSchema(Actor actor) {
        var fixture = fixture(actor);
        var old = await(client.create(raw(fixture, qso(fixture), List.of())));
        ensure(old.getReceivedReply() == null && old.currentReceivedIds().isEmpty() && old.allReceivedIds().isEmpty(),
            "无来物来源的既有Card未保持空来源和空关联");
        var source = receipt(fixture, ReceivedItem.Kind.EYEBALL);
        var value = raw(fixture, qso(fixture), List.of(source.getMetadata().getName()));
        var s = value.getSpec();
        value.setSpec(new Card.Spec(s.callsignId(), s.cardDesignId(), s.batchId(), s.designName(), List.of(), s.stage(),
            s.released(), s.deleted(), s.release(), s.deletion(), s.createdBy(), s.createdAt(), s.updatedBy(), s.updatedAt()));
        var originalLink = value.getReceivedLinks().getFirst();
        value.setReceivedLinks(List.of(new Card.ReceivedLink(originalLink.requestId(), originalLink.receivedItemId(),
            originalLink.receivedNumber(), null, source.getMetadata().getVersion(), null,
            originalLink.actor(), originalLink.at(), null)));
        value.setReceivedReply(new Card.ReceivedReply(source.getMetadata().getName(), "R-000001", "m504p-source-digest"));
        value.setEyeball(new Card.EyeballSnapshot(null, new EyeballFields("BI1M504P", "BG4M504/P", "2026-10-28",
            "12:34:56", "独立交换地点", "卡面留言"), EyeballExchange.Kind.OFFLINE, "实际线下场合"));
        value.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, actor.username(), Instant.now()));
        String json = JsonUtils.objectToJson(value);
        var tree = await(Mono.fromCallable(() -> JsonUtils.mapper().readTree(json)));
        ensure(tree.path("eyeball").has("exchangeId") && tree.path("eyeball").path("exchangeId").isNull(),
            "直接来物眼球来源未真实序列化无exchangeId");
        ensure(tree.path("receivedReply").path("digest").isTextual()
            && !tree.path("receivedLinks").path(0).has("cardVersion"),
            "回卡来源摘要不是字符串，或首次同写关联未省略未知Card版本");
        await(client.create(JsonUtils.jsonToObject(json, Card.class)));
        var current = await(client.get(Card.class, value.getMetadata().getName()));
        ensure(current.getReceivedReply().equals(value.getReceivedReply()) && current.getEyeball().equals(value.getEyeball())
            && current.getHandover().equals(value.getHandover()) && current.currentExchangeId() == null
            && current.getSpec().qsoSnapshots().isEmpty() && current.type() == Card.Type.EYEBALL_OFFLINE
            && current.getReceivedLinks().getFirst().cardVersion() == null
            && current.getReceivedLinks().getFirst().unlink() == null,
            "真实Schema或回读修改直接来物来源、实际时间场合，或伪造exchange/QSO来源");
        return Map.of("legacySourceRemainsNull", true, "directSourcePersisted", true,
            "exchangeIdRemainsNull", true, "qsoSnapshots", 0, "actualUtcTime", "12:34:56");
    }

    private Map<String, Object> failedWrite(Actor actor, boolean unlink, Fault fault) {
        var fixture = fixture(actor);
        var item = receipt(fixture);
        var initial = await(client.create(raw(fixture, qso(fixture), List.of())));
        String id = item.getMetadata().getName();
        var input = new ReceivedCardModels.Link(UUID.randomUUID().toString(), initial.getMetadata().getName(),
            initial.getMetadata().getVersion(), item.getMetadata().getVersion(), null);
        var clean = services(client);
        if (unlink) { await(clean.links().link(actor, fixture.callsignId(), id, input)); }
        var before = await(client.get(Card.class, initial.getMetadata().getName()));
        var end = new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), before.getMetadata().getVersion(), "人工纠错解除");
        var failed = services(failingWrite(fault));
        expectStatus(503, () -> mutate(failed, actor, fixture, id, initial.getMetadata().getName(), input, end, unlink));
        expectStatus(503, () -> await(failed.gate().run(() -> client.countBy(Card.class, scope(fixture)))));
        var persisted = await(client.get(Card.class, initial.getMetadata().getName()));
        long expected = unlink ? (fault == Fault.BEFORE_WRITE ? 1 : 0) : (fault == Fault.BEFORE_WRITE ? 0 : 1);
        ensure(count("currentReceivedIds", id) == expected
            && persisted.currentReceivedIds().contains(id) == (expected == 1), "关联写入故障后的真实索引和Card事实不一致");
        var recovered = services(client);
        var result = mutate(recovered, actor, fixture, id, initial.getMetadata().getName(), input, end, unlink);
        var replay = mutate(recovered, actor, fixture, id, initial.getMetadata().getName(), input, end, unlink);
        var current = await(client.get(Card.class, initial.getMetadata().getName()));
        ensure(result.equals(replay) && result.current() != unlink && current.getReceivedLinks().size() == 1
            && count("currentReceivedIds", id) == (unlink ? 0 : 1), "新局部服务恢复产生重复关系或丢失当前结果");
        var original = current.getReceivedLinks().getFirst();
        ensure(original.actor().equals(actor.username()) && (fault != Fault.AFTER_COMMIT
            || current.getReceivedLinks().equals(persisted.getReceivedLinks())), "提交后恢复改变原关联操作者或UTC时间");
        ensure(current.getPendingAudit() == null && businessEvents(current, unlink ? "UNLINK_RECEIVED" : "LINK_RECEIVED") == 1,
            "关联故障恢复未补记唯一原审计");
        return Map.of("action", unlink ? "UNLINK" : "LINK", "fault", fault.name(), "gatePaused", true,
            "currentAtFailure", expected, "relationsAfterRecovery", 1, "sameJvmServiceRecreation", true,
            "repeatResultUnchanged", true);
    }

    private Map<String, Object> failedAudit(Actor actor, boolean unlink) {
        var fixture = fixture(actor);
        var item = receipt(fixture);
        var initial = await(client.create(raw(fixture, qso(fixture), List.of())));
        String id = item.getMetadata().getName();
        var command = new ReceivedCardModels.Link(UUID.randomUUID().toString(), initial.getMetadata().getName(),
            initial.getMetadata().getVersion(), item.getMetadata().getVersion(), null);
        if (unlink) { await(services(client).links().link(actor, fixture.callsignId(), id, command)); }
        var before = await(client.get(Card.class, initial.getMetadata().getName()));
        var end = new ReceivedCardModels.Unlink(UUID.randomUUID().toString(), before.getMetadata().getVersion(), "人工纠错解除");
        var failed = services(lostAuditAcknowledgement());
        expectStatus(503, () -> mutate(failed, actor, fixture, id, initial.getMetadata().getName(), command, end, unlink));
        var pending = await(client.get(Card.class, initial.getMetadata().getName()));
        var event = pending.getPendingAudit();
        ensure(event != null && businessEvents(pending, event.action()) == 1, "审计丢失回执后无原持久事件");
        var recovered = services(client);
        mutate(recovered, actor, fixture, id, initial.getMetadata().getName(), command, end, unlink);
        await(recovered.cards().retryAudit(actor, fixture.callsignId(), initial.getMetadata().getName()));
        var current = await(client.get(Card.class, initial.getMetadata().getName()));
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(event.occurredAt())));
        ensure(current.getPendingAudit() == null && current.getReceivedLinks().equals(pending.getReceivedLinks())
            && current.getSpec().equals(pending.getSpec())
            && auditEntries.stream().filter(row -> row.id().equals(event.id())).map(row -> row.withRecordedAt(null)).toList().equals(List.of(event.withRecordedAt(null))),
            "关联补审计改写业务、原操作者时间或追加重复事件");
        return Map.of("action", unlink ? "UNLINK" : "LINK", "sameJvmServiceRecreation", true,
            "originalAuditEventCount", 1, "originalActorAndTimePreserved", true, "businessUnchanged", true);
    }

    private Map<String, Object> linkRelease(Actor actor) {
        var fixture = fixture(actor);
        var item = receipt(fixture);
        var card = await(client.create(raw(fixture, qso(fixture), List.of())));
        var local = services(client);
        var input = new ReceivedCardModels.Link(UUID.randomUUID().toString(), card.getMetadata().getName(),
            card.getMetadata().getVersion(), item.getMetadata().getVersion(), null);
        var pair = await(Mono.zip(local.links().link(actor, fixture.callsignId(), item.getMetadata().getName(), input).materialize(),
            local.cards().release(actor, fixture.callsignId(), card.getMetadata().getName(),
                new CardModels.ChangeCard(card.getMetadata().getVersion())).materialize()));
        ensure(pair.getT1().hasValue() || pair.getT2().hasValue(), "关联和释放并发均未成功");
        for (var signal : List.of(pair.getT1(), pair.getT2())) {
            if (signal.hasError()) {
                ensure(signal.getThrowable() instanceof ResponseStatusException status && status.getStatusCode().value() == 409,
                    "关联释放竞态返回非版本冲突失败");
            }
        }
        var current = await(client.get(Card.class, card.getMetadata().getName()));
        if (!current.getSpec().released()) {
            await(local.cards().release(actor, fixture.callsignId(), card.getMetadata().getName(),
                new CardModels.ChangeCard(current.getMetadata().getVersion())));
        }
        var released = await(client.get(Card.class, card.getMetadata().getName()));
        ensure(released.getSpec().released() && released.currentReceivedIds().isEmpty()
            && count("currentReceivedIds", item.getMetadata().getName()) == 0,
            "竞态收敛后已释放Card仍持有当前来物索引");
        return Map.of("realConcurrentSubscriptions", true, "releasedAfterResolution", true, "currentReceivedIndex", 0);
    }

    private Map<String, Object> failedReply(Actor actor, boolean eyeball, Fault fault, boolean auditFault) {
        var fixture = fixture(actor);
        var item = receipt(fixture, eyeball ? ReceivedItem.Kind.EYEBALL : ReceivedItem.Kind.QSL);
        var qso = eyeball ? null : qso(fixture);
        String request = UUID.randomUUID().toString();
        String id = RequestIdentity.name("received-reply", fixture.callsignId() + ":" + actor.username(), request);
        var qslInput = eyeball ? null : new CardReplyModels.ReplyQsl(
            new CardModels.CreateCard(request, fixture.batchId(), List.of(qso.getMetadata().getName())),
            item.getMetadata().getVersion(), null);
        var eyeInput = eyeball ? new CardReplyModels.ReplyEyeball(request, fixture.batchId(), fixture.designVersion(), fixture.batchVersion(),
            item.getMetadata().getVersion(), EyeballExchange.Kind.ONLINE,
            new EyeballFields("BI1M504P", "BG4M504/P", "2026-10-28", "12:34", null, "真实回卡探针"), null, null) : null;
        var failed = services(auditFault ? lostAuditAcknowledgement() : failingCardCreate(fault));
        expectStatus(503, () -> reply(failed, actor, fixture, item, qslInput, eyeInput));
        boolean present = await(client.fetch(Card.class, id).hasElement());
        ensure(present == (auditFault || fault == Fault.AFTER_COMMIT), "回卡故障后的真实Card存在性与故障点不符");
        Card pending = present ? await(client.get(Card.class, id)) : null;
        ensure(count("currentReceivedIds", item.getMetadata().getName()) == (present ? 1 : 0),
            "回卡故障保存了缺少Card的关系，或Card未包含原子初始关联");
        if (present) {
            ensure(pending.getReceivedReply() != null && pending.getReceivedReply().receivedItemId().equals(item.getMetadata().getName())
                && pending.getReceivedReply().digest() != null && !pending.getReceivedReply().digest().isBlank()
                && pending.getReceivedLinks().size() == 1 && pending.getPendingAudit() != null,
                "提交后的回卡缺少稳定来源摘要、完整初始关联或待补审计");
        }
        if (!auditFault) {
            expectStatus(503, () -> await(failed.gate().run(() -> client.countBy(Card.class, scope(fixture)))));
        }
        var recovered = services(client);
        var first = reply(recovered, actor, fixture, item, qslInput, eyeInput);
        var again = reply(recovered, actor, fixture, item, qslInput, eyeInput);
        var current = await(client.get(Card.class, id));
        ensure(first.equals(again) && first.cardId().equals(id) && current.getReceivedLinks().size() == 1
            && current.currentReceivedIds().equals(java.util.Set.of(item.getMetadata().getName()))
            && current.getReceivedReply() != null && current.getPendingAudit() == null
            && await(client.countBy(Card.class, scope(fixture))) == 1,
            "恢复原回卡请求后没有唯一完整Card、来源和关联");
        ensure(eyeball ? current.getSpec().qsoSnapshots().isEmpty() && current.currentExchangeId() == null
            : current.getSpec().qsoSnapshots().size() == 1
                && count("spec.currentQsoIds", qso.getMetadata().getName()) == 1,
            "回卡恢复改变真实QSO占用或为直接眼球回卡伪造交换来源");
        if (pending != null) {
            ensure(current.getReceivedReply().equals(pending.getReceivedReply())
                && current.getReceivedLinks().equals(pending.getReceivedLinks())
                && current.getSpec().equals(pending.getSpec()), "提交后恢复改变原回卡来源、内容或关联操作者时间");
            var originalEvent = pending.getPendingAudit();
            var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(originalEvent.occurredAt())));
            ensure(auditEntries.stream().filter(event -> event.id().equals(originalEvent.id())).map(event -> event.withRecordedAt(null)).toList()
                .equals(List.of(originalEvent.withRecordedAt(null))), "恢复回卡未保留唯一原审计事件和身份时间");
        }
        var released = await(recovered.cards().release(actor, fixture.callsignId(), id,
            new CardModels.ChangeCard(first.version())));
        ensure(reply(recovered, actor, fixture, item, qslInput, eyeInput).equals(released)
            && count("currentReceivedIds", item.getMetadata().getName()) == 0
            && await(client.countBy(Card.class, scope(fixture))) == 1,
            "已恢复回卡释放后，旧创建请求复活原关系或创建第二张实体卡");
        return Map.of("type", eyeball ? "EYEBALL" : "QSL", "fault", auditFault ? "AUDIT_ACK_LOST" : fault.name(),
            "persistedAtFailure", present, "cardAndLinkAtomic", true, "recoveredPhysicalCards", 1,
            "sourceDigestPreserved", true, "releaseReplayDoesNotRevive", true, "sameJvmServiceRecreation", true);
    }

    private CardModels.CardView reply(Services services, Actor actor, Fixture fixture, ReceivedItem item,
                                      CardReplyModels.ReplyQsl qsl, CardReplyModels.ReplyEyeball eyeball) {
        return qsl != null ? await(services.replies().qsl(actor, fixture.callsignId(), item.getMetadata().getName(), qsl))
            : await(services.replies().eyeball(actor, fixture.callsignId(), item.getMetadata().getName(), eyeball));
    }

    private ReceivedCardModels.Mutation mutate(Services services, Actor actor, Fixture fixture, String item,
                                               String card, ReceivedCardModels.Link link,
                                               ReceivedCardModels.Unlink end, boolean unlink) {
        return unlink ? await(services.links().unlink(actor, fixture.callsignId(), item, card, end))
            : await(services.links().link(actor, fixture.callsignId(), item, link));
    }

    private long businessEvents(Card card, String action) {
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(card.getSpec().createdAt())));
        return auditEntries.stream().filter(event -> event.objectId().equals(card.getMetadata().getName())
            && event.action().equals(action)).count();
    }

    private Services services(ReactiveExtensionClient target) {
        var gate = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        gate.indexesReady();
        var receivedGate = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        receivedGate.indexesReady();
        var audit = new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var images = new CardImageService(target);
        var stock = new StockService(target, callsigns, gate, audit, images);
        var qsoGate = QsoProbeSupport.readyOperations();
        var rules = new ReceivedCardLinks(target, callsigns);
        var cards = new CardService(target, callsigns, stock, gate, audit, images, qsoGate, receivedGate);
        return new Services(new ReceivedCardService(target, callsigns, gate, receivedGate, audit, rules), cards,
            new CardReplyService(target, callsigns, cards, gate, receivedGate, qsoGate, rules), gate);
    }

    private ReactiveExtensionClient failingWrite(Fault fault) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = method.getName().equals("update") && args != null && args.length == 1
                    && args[0] instanceof Card && armed.compareAndSet(true, false);
                if (intercept && fault == Fault.BEFORE_WRITE) {
                    return Mono.error(new IllegalStateException("M504 probe: before Card update"));
                }
                Object result;
                try { result = method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M504 probe: acknowledgement lost after real Card commit"))) : result;
            });
    }

    private ReactiveExtensionClient failingCardCreate(Fault fault) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = method.getName().equals("create") && args != null && args.length == 1
                    && args[0] instanceof Card && armed.compareAndSet(true, false);
                if (intercept && fault == Fault.BEFORE_WRITE) {
                    return Mono.error(new IllegalStateException("M504 probe: before reply Card create"));
                }
                Object result;
                try { result = method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M504 probe: acknowledgement lost after real reply Card commit"))) : result;
            });
    }

    private ReactiveExtensionClient lostAuditAcknowledgement() {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = (method.getName().equals("create") || method.getName().equals("update"))
                    && args != null && args.length == 1 && args[0] instanceof DailyAudit && armed.compareAndSet(true, false);
                Object result;
                try { result = method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M504 probe: acknowledgement lost after real audit commit"))) : result;
            });
    }

    private ReceivedItem receipt(Fixture fixture) {
        return receipt(fixture, ReceivedItem.Kind.QSL);
    }

    private ReceivedItem receipt(Fixture fixture, ReceivedItem.Kind kind) {
        var value = new ReceivedItem();
        value.setMetadata(RequestIdentity.metadata("m504p-received-" + UUID.randomUUID()));
        Instant now = Instant.now();
        value.setSpec(new ReceivedItem.Spec(fixture.callsignId(), 1L,
            new ReceivedFields(kind, "BG4M504/P", "2026-10-28", null, "独立真实平台实物"),
            fixture.actor().username(), now, fixture.actor().username(), now));
        value.setCreationDigest("m504p-" + UUID.randomUUID());
        return await(client.create(value));
    }

    private static ListOptions scope(Fixture fixture) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", fixture.callsignId())).build();
    }

    private Fixture fixture(Actor actor) {
        var instance = await(callsigns.create(actor, new ApiModels.CreateInstance(UUID.randomUUID().toString(), "BI1M504P")));
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var stock = new StockService(client, callsigns, operations, new AuditWriter(client, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new CardImageService(client));
        var design = await(stock.createDesign(actor, instance.callsignId(), new StockModels.CreateDesign(
            UUID.randomUUID().toString(), "M504 isolated probe", null, CardDesign.Purpose.BOTH, "1", true, 2L)));
        var batch = await(stock.createBatch(actor, instance.callsignId(), new StockModels.CreateBatch(
            UUID.randomUUID().toString(), design.cardDesignId(), "M504 isolated stock", 20L, 20L)));
        return new Fixture(actor, instance.callsignId(), design.cardDesignId(), batch.batchId(), design.version(), batch.version());
    }

    private Qso qso(Fixture fixture) {
        var value = await(qsos.create(fixture.actor(), fixture.callsignId(), new ApiModels.CreateQso(
            UUID.randomUUID().toString(), "2026-10-28", "12:00", "BI1M504P", "BG4M504/P", "SSB", "20m", null,
            "北京", null, null, "探针地址", null, null, null, null, null, null, null, null, null, null, null)));
        return await(client.get(Qso.class, value.qsoId()));
    }

    private static Card raw(Fixture fixture, Qso qso, List<String> items) {
        Instant now = Instant.now();
        var card = new Card();
        card.setMetadata(RequestIdentity.metadata("m504p-card-" + UUID.randomUUID()));
        card.setSpec(new Card.Spec(fixture.callsignId(), fixture.designId(), fixture.batchId(), "M504 isolated probe",
            List.of(new Card.QsoSnapshot(qso.getMetadata().getName(), qso.getSpec().activityId(), qso.getSpec().fields(),
                qso.getActivityName())), Card.Stage.CREATION, false, false, null, null,
            fixture.actor().username(), now, fixture.actor().username(), now));
        card.setReceivedLinks(items.stream().map(id -> new Card.ReceivedLink(UUID.randomUUID().toString(), id,
            "R-000001", 1L, 1L, null, fixture.actor().username(), now, null)).toList());
        return card;
    }

    private long count(String index, String id) {
        return await(client.countBy(Card.class, ListOptions.builder().andQuery(equal(index, id)).build()));
    }

    private static <T> T await(Mono<T> value) {
        T result = value.block(WAIT);
        if (result == null) { throw new ProbeFailure("平台探针未返回预期结果"); }
        return result;
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable action) {
        try { action.run(); }
        catch (RuntimeException error) {
            ensure(expected.isInstance(error), "平台拒绝类型与预期不一致");
            return;
        }
        throw new ProbeFailure("预期平台拒绝，但操作成功");
    }

    private static void expectStatus(int status, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == status, "业务拒绝状态与预期不一致");
            return;
        }
        throw new ProbeFailure("预期业务拒绝，但操作成功");
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) { throw new ProbeFailure(message); }
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }

    private record Fixture(Actor actor, String callsignId, String designId, String batchId,
                           Long designVersion, Long batchVersion) { }
    private record Services(ReceivedCardService links, CardService cards, CardReplyService replies, CardOperations gate) { }
    private enum Fault { BEFORE_WRITE, AFTER_COMMIT }
    private static class ProbeFailure extends IllegalStateException {
        ProbeFailure(String message) { super(message); }
    }
    public record Check(String name, boolean passed, Map<String, Object> evidence, String errorType, String error) { }
    public record Report(String runId, Instant startedAt, Instant finishedAt, String scope, boolean passed, List<Check> checks) { }
}
