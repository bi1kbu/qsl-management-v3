package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.Qso;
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

/** Real multi-QSO storage checks included only in the explicit halo-test JAR. */
@Component
public class M4RelationsProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M4RelationsProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                   CallsignService callsigns, QsoService qsos) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.qsos = qsos;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm4relationsprobe.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator(request).flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "关键关系探针正在执行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(report.passed() ? HttpStatus.OK
                        : HttpStatus.INTERNAL_SERVER_ERROR, report));
            }))
            .GET("/result", request -> administrator(request).flatMap(actor -> {
                var report = lastReport;
                return report == null
                    ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无关键关系探针结果"))
                    : json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report);
            }))
            .build();
    }

    private Mono<Actor> administrator(ServerRequest request) {
        if (request.uri().getPort() != 8091 && request.uri().getPort() != 8092) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在8091/8092测试实例可用"));
        }
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "关键关系探针仅允许超级管理员执行和查看")));
    }

    private Report verify(Actor actor) {
        Instant startedAt = Instant.now();
        var checks = new ArrayList<Check>();
        check(checks, "overlapping-multi-qso-unique-index", () -> overlappingCards(actor));
        check(checks, "multi-qso-concurrent-service-and-repeated-buttons", () -> repeatedButtons(actor));
        for (var fault : WriteFault.values()) {
            check(checks, "multi-qso-create-" + fault.name().toLowerCase(),
                () -> failedWrite(actor, false, fault));
            check(checks, "multi-qso-release-" + fault.name().toLowerCase(),
                () -> failedWrite(actor, true, fault));
        }
        check(checks, "multi-qso-create-daily-audit-ack-lost", () -> failedAudit(actor, false));
        check(checks, "multi-qso-release-daily-audit-ack-lost", () -> failedAudit(actor, true));
        lastReport = new Report(UUID.randomUUID().toString(),
            "Real Halo Extension storage; fault wrappers before writes or after real commit; recovery uses fresh service state, not process restart",
            actor.username(), startedAt, Instant.now(), checks.stream().allMatch(Check::passed), List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, String name, Supplier<Map<String, Object>> action) {
        Instant startedAt = Instant.now();
        try {
            var evidence = action.get();
            checks.add(new Check(name, true, startedAt, Instant.now(), evidence, null, null));
        } catch (RuntimeException error) {
            checks.add(new Check(name, false, startedAt, Instant.now(), Map.of(),
                error.getClass().getName(), error.getMessage()));
        }
    }

    private Map<String, Object> overlappingCards(Actor actor) {
        var fixture = fixture(actor, "overlap");
        var first = qso(fixture);
        var shared = qso(fixture);
        var last = qso(fixture);
        var a = rawCard(fixture, List.of(first, shared));
        var b = rawCard(fixture, List.of(shared, last));
        var results = await(Mono.zip(client.create(a).materialize(), client.create(b).materialize()));
        var signals = List.of(results.getT1(), results.getT2());
        ensure(signals.stream().filter(Signal::hasValue).count() == 1
            && signals.stream().filter(signal -> signal.getThrowable() instanceof DuplicateKeyException).count() == 1,
            "重叠多 QSO 的两个 Card 必须恰好一次成功、一次唯一冲突：" + signals);
        var winner = signals.stream().filter(Signal::hasValue).findFirst().orElseThrow().get();
        var loser = winner.getMetadata().getName().equals(a.getMetadata().getName()) ? b : a;
        ensure(!await(client.fetch(Card.class, loser.getMetadata().getName()).hasElement()), "失败整卡仍持久化");
        ensure(winner.getSpec().qsoSnapshots().size() == 2 && count(shared) == 1, "成功卡快照或共享关联不完整");
        String freeId = loser.currentQsoIds().stream()
            .filter(id -> !winner.currentQsoIds().contains(id)).findFirst().orElseThrow();
        ensure(count(freeId) == 0, "失败多 QSO 卡留下部分关联索引");
        var free = freeId.equals(first.getMetadata().getName()) ? first : last;
        var reused = await(services(client).cards().create(actor, fixture.callsignId(), command(fixture, List.of(free))));
        ensure(count(freeId) == 1 && reused.currentQsoIds().size() == 1, "冲突回滚后空闲 QSO 不能建卡");
        return evidence(fixture, "winnerCardId", winner.getMetadata().getName(),
            "failedCardId", loser.getMetadata().getName(), "sharedQsoId", shared.getMetadata().getName(),
            "freeQsoReusedCardId", reused.cardId(), "persistedWholeCards", 1, "partialAssociations", 0);
    }

    private Map<String, Object> repeatedButtons(Actor actor) {
        var fixture = fixture(actor, "repeat");
        var sources = List.of(qso(fixture), qso(fixture));
        var services = services(client);
        var original = command(fixture, sources);
        var results = await(Mono.zip(
            services.cards().create(actor, fixture.callsignId(), original).materialize(),
            services.cards().create(actor, fixture.callsignId(), command(fixture, sources)).materialize()));
        var signals = List.of(results.getT1(), results.getT2());
        ensure(signals.stream().filter(Signal::hasValue).count() == 1
            && signals.stream().filter(signal -> signal.getThrowable() instanceof CardCreationConflict).count() == 1,
            "两个业务请求争用同组 QSO 未返回一次成功、一次已占用");
        var created = signals.stream().filter(Signal::hasValue).findFirst().orElseThrow().get();
        ensure(await(services.cards().create(actor, fixture.callsignId(), original)).equals(created),
            "相同建卡请求未返回原卡");
        var hidden = await(services.cards().softDelete(actor, fixture.callsignId(), created.cardId(),
            new CardModels.ChangeCard(created.version())));
        ensure(hidden.deleted() && sources.stream().allMatch(qso -> count(qso) == 1), "软删解除多 QSO 关联");
        expectStatus(409, () -> await(services.cards().create(actor, fixture.callsignId(), command(fixture, sources))));
        ensure(await(services.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst())).occupied() == 1,
            "软删未保持一张占用");
        var releaseCommand = new CardModels.ChangeCard(hidden.version());
        var releases = await(Mono.zip(services.cards().release(actor, fixture.callsignId(), hidden.cardId(), releaseCommand),
            services.cards().release(actor, fixture.callsignId(), hidden.cardId(), releaseCommand)));
        ensure(releases.getT1().equals(releases.getT2()), "并发重复释放制造新版本或新释放事实");
        var released = releases.getT1();
        ensure(sources.stream().allMatch(qso -> count(qso) == 0)
            && released.qsoSnapshots().equals(created.qsoSnapshots()), "释放未清空全部当前关联或改变历史快照");
        var replacement = await(services.cards().create(actor, fixture.callsignId(), command(fixture, sources)));
        ensure(replacement.currentQsoIds().size() == 2 && sources.stream().allMatch(qso -> count(qso) == 1),
            "释放后全部 QSO 未能重新归入同一张新卡");
        ensure(await(services.cards().create(actor, fixture.callsignId(), original)).equals(released), "旧建卡请求复活原卡");
        ensure(events(created.cardId(), "CREATE").size() == 1 && events(created.cardId(), "RELEASE").size() == 1,
            "重复按钮制造重复建卡或释放审计");
        return evidence(fixture, "cardId", created.cardId(), "replacementCardId", replacement.cardId(),
            "qsoIds", sources.stream().map(qso -> qso.getMetadata().getName()).toList(),
            "softDeletedOccupied", 1, "releaseRetrySameVersion", true, "releaseEvents", 1);
    }

    private Map<String, Object> failedWrite(Actor actor, boolean release, WriteFault fault) {
        var fixture = fixture(actor, (release ? "release-" : "create-") + fault.name().toLowerCase());
        var sources = List.of(qso(fixture), qso(fixture));
        var command = command(fixture, sources);
        String cardId = RequestIdentity.name("card", fixture.callsignId() + ":" + actor.username(), command.requestId());
        var created = release ? await(services(client).cards().create(actor, fixture.callsignId(), command)) : null;
        var input = release ? new CardModels.ChangeCard(created.version()) : null;
        var failed = services(failingWrite(release ? "update" : "create", fault));
        expectStatus(503, () -> {
            if (release) { await(failed.cards().release(actor, fixture.callsignId(), cardId, input)); }
            else { await(failed.cards().create(actor, fixture.callsignId(), command)); }
        });
        expectStatus(503, () -> await(failed.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst())));
        var persisted = await(client.fetch(Card.class, cardId).map(card -> List.of(card)).defaultIfEmpty(List.of()));
        long expectedRelations = release ? (fault == WriteFault.BEFORE_WRITE ? 1 : 0)
            : (fault == WriteFault.BEFORE_WRITE ? 0 : 1);
        ensure(sources.stream().allMatch(qso -> count(qso) == expectedRelations), "故障后多 QSO 关联出现部分结果");
        ensure(persisted.size() == (release || fault == WriteFault.AFTER_COMMIT ? 1 : 0), "持久化结果与故障点不符");
        persisted.forEach(card -> ensure(card.getSpec().qsoSnapshots().size() == 2, "持久卡片丢失部分快照"));
        var recovered = services(client);
        var result = release ? await(recovered.cards().release(actor, fixture.callsignId(), cardId, input))
            : await(recovered.cards().create(actor, fixture.callsignId(), command));
        var retry = release ? await(recovered.cards().release(actor, fixture.callsignId(), cardId, input))
            : await(recovered.cards().create(actor, fixture.callsignId(), command));
        ensure(result.equals(retry) && result.qsoSnapshots().size() == 2, "故障恢复后重复命令产生新业务变化");
        ensure(sources.stream().allMatch(qso -> count(qso) == (release ? 0 : 1)), "恢复后关联不完整");
        var inventory = await(recovered.stock().summaries(actor, fixture.callsignId(), List.of(fixture.designId())).map(inventoryPage -> inventoryPage.items().getFirst()));
        ensure(inventory.occupied() == (release ? 0 : 1), "恢复后库存不是一张卡的派生占用");
        ensure(events(cardId, release ? "RELEASE" : "CREATE").size() == 1, "故障恢复重复了业务审计");
        if (release) { ensure(result.qsoSnapshots().equals(created.qsoSnapshots()), "释放恢复改变原快照"); }
        return evidence(fixture, "cardId", cardId, "fault", fault.name(), "action", release ? "RELEASE" : "CREATE",
            "relationsPerQsoAtFailure", expectedRelations, "persistedCardsAtFailure", persisted.size(),
            "recoveredOccupied", inventory.occupied(), "retrySameVersion", true, "businessAuditEvents", 1);
    }

    private Map<String, Object> failedAudit(Actor actor, boolean release) {
        var fixture = fixture(actor, release ? "release-audit" : "create-audit");
        var sources = List.of(qso(fixture), qso(fixture));
        var command = command(fixture, sources);
        String cardId = RequestIdentity.name("card", fixture.callsignId() + ":" + actor.username(), command.requestId());
        var created = release ? await(services(client).cards().create(actor, fixture.callsignId(), command)) : null;
        var input = release ? new CardModels.ChangeCard(created.version()) : null;
        var failed = services(lostAuditAcknowledgement());
        expectStatus(503, () -> {
            if (release) { await(failed.cards().release(actor, fixture.callsignId(), cardId, input)); }
            else { await(failed.cards().create(actor, fixture.callsignId(), command)); }
        });
        var pending = await(client.get(Card.class, cardId));
        var originalEvent = pending.getPendingAudit();
        ensure(originalEvent != null && sources.stream().allMatch(qso -> count(qso) == (release ? 0 : 1)),
            "审计丢回执后业务未完整提交或无持久待补项");
        ensure(events(cardId, originalEvent.action()).stream().map(event -> event.withRecordedAt(null)).toList().equals(List.of(originalEvent.withRecordedAt(null))), "审计丢回执前没有真实保存唯一事件");
        var recovered = services(client);
        var result = release ? await(recovered.cards().release(actor, fixture.callsignId(), cardId, input))
            : await(recovered.cards().create(actor, fixture.callsignId(), command));
        await(recovered.cards().retryAudit(actor, fixture.callsignId(), cardId));
        var current = await(client.get(Card.class, cardId));
        ensure(current.getPendingAudit() == null && current.getSpec().equals(pending.getSpec()),
            "补记重写业务事实或未清除持久待补项");
        ensure(events(cardId, originalEvent.action()).stream().map(event -> event.withRecordedAt(null)).toList().equals(List.of(originalEvent.withRecordedAt(null))), "恢复追加重复或更改原审计");
        ensure(result.qsoSnapshots().size() == 2 && result.released() == release, "补记恢复未保留整张卡片");
        return evidence(fixture, "cardId", cardId, "action", originalEvent.action(), "eventId", originalEvent.id(),
            "eventActor", originalEvent.actor(), "eventOccurredAt", originalEvent.occurredAt(),
            "businessAuditEvents", 1, "businessSpecUnchanged", true, "auditPendingAfterRecovery", false);
    }

    private ReactiveExtensionClient failingWrite(String writeMethod, WriteFault fault) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = method.getName().equals(writeMethod) && args != null && args.length == 1
                    && args[0] instanceof Card && armed.compareAndSet(true, false);
                if (intercept && fault == WriteFault.BEFORE_WRITE) {
                    return Mono.error(new IllegalStateException("M4 relations probe: before Card write"));
                }
                Object result;
                try { result = method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M4 relations probe: Card acknowledgement lost after real commit"))) : result;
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
                    new IllegalStateException("M4 relations probe: DailyAudit acknowledgement lost after real commit"))) : result;
            });
    }

    private Fixture fixture(Actor actor, String label) {
        var instance = await(callsigns.create(actor, new ApiModels.CreateInstance(requestId(), "M4-REL-" + label)));
        var services = services(client);
        var design = await(services.stock().createDesign(actor, instance.callsignId(),
            new StockModels.CreateDesign(requestId(), "M4 关键关系探针卡款", null,
                new CardDesign.Usages(true, false, false), null, true, 2L, 10L)));

        return new Fixture(actor, instance.callsignId(), design.cardDesignId());
    }

    private Qso qso(Fixture fixture) {
        var created = await(qsos.create(fixture.actor(), fixture.callsignId(), new ApiModels.CreateQso(requestId(),
            "2026-10-26", "12:00", "M4-REL", "BG4ABC/P", "SSB", "20m", "14.25",
            "北京", null, null, "探针地址", null, null, null, null, null, null, null, null, null, null, null)));
        return await(client.get(Qso.class, created.qsoId()));
    }

    private Services services(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var audit = new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var images = new CardImageService(target);
        var stock = new StockService(target, callsigns, operations, audit, images, new com.bi1kbu.qsl.application.ApplicationReservations(target));
        return new Services(stock, new CardService(target, callsigns, stock, operations, audit, images,
            QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty()));
    }

    private Card rawCard(Fixture fixture, List<Qso> sources) {
        var card = new Card();
        Instant now = Instant.now();
        card.setMetadata(RequestIdentity.metadata("m4-rel-card-" + UUID.randomUUID()));
        card.setSpec(new Card.Spec(fixture.callsignId(), fixture.designId(), "M4 关键关系探针卡款",
            sources.stream().map(qso -> new Card.QsoSnapshot(qso.getMetadata().getName(), qso.getSpec().activityId(),
                qso.getSpec().fields(), qso.getActivityName())).toList(), Card.Stage.CREATION, false, false,
            null, null, fixture.actor().username(), now, fixture.actor().username(), now));
        return card;
    }

    private static CardModels.CreateCard command(Fixture fixture, List<Qso> sources) {
        return new CardModels.CreateCard(requestId(), fixture.designId(),
            sources.stream().map(qso -> qso.getMetadata().getName()).toList());
    }

    private long count(Qso qso) { return count(qso.getMetadata().getName()); }

    private long count(String qsoId) {
        return await(client.countBy(Card.class, ListOptions.builder().andQuery(equal("spec.currentQsoIds", qsoId)).build()));
    }

    private List<AuditEvent> events(String cardId, String action) {
        var card = await(client.get(Card.class, cardId));
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(card.getSpec().createdAt())));
        return auditEntries.stream()
            .filter(event -> event.objectId().equals(cardId) && event.action().equals(action)).toList();
    }

    private static <T> T await(Mono<T> operation) {
        T result = operation.block(WAIT);
        if (result == null) { throw new IllegalStateException("平台探针操作未返回预期结果"); }
        return result;
    }

    private static void expectStatus(int status, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == status, "预期 HTTP " + status + "，实际 " + error.getStatusCode().value());
            return;
        }
        throw new IllegalStateException("预期 HTTP " + status + "，操作却成功");
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) { throw new IllegalStateException(message); }
    }

    private static Map<String, Object> evidence(Fixture fixture, Object... values) {
        var result = new LinkedHashMap<String, Object>();
        result.put("callsignId", fixture.callsignId());
        result.put("cardDesignId", fixture.designId());
        for (int i = 0; i < values.length; i += 2) { result.put((String) values[i], values[i + 1]); }
        return Map.copyOf(result);
    }

    private static String requestId() { return UUID.randomUUID().toString(); }

    private static Mono<ServerResponse> json(HttpStatus status, Object report) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(report);
    }

    private enum WriteFault { BEFORE_WRITE, AFTER_COMMIT }
    private record Fixture(Actor actor, String callsignId, String designId) { }
    private record Services(StockService stock, CardService cards) { }
    public record Check(String name, boolean passed, Instant startedAt, Instant finishedAt,
                        Map<String, Object> evidence, String errorType, String errorMessage) { }
    public record Report(String runId, String scope, String executedBy, Instant startedAt,
                         Instant finishedAt, boolean passed, List<Check> checks) { }
}
