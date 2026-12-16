package com.bi1kbu.qsl.audit;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.qso.QsoProbeSupport;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
import run.halo.app.extension.ReactiveExtensionClient;

/** Real Extension checks packaged only in the explicit halo-test artifact. */
@Component
public class M0AuditProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M0AuditProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslauditprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "M0 日审计平台探针正在执行"));
                }
                return Mono.fromCallable(() -> verify(actor))
                    .subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, failure ->
                        json(HttpStatus.INTERNAL_SERVER_ERROR, failure.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> {
                var report = lastReport;
                return report == null
                    ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "当前进程尚无日审计平台探针报告"))
                    : json(HttpStatus.OK, report);
            })).build();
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
        var scope = fixture(actor, "day", 1);
        check(run, "platform-first-day-concurrent-create", () -> firstDay(scope));
        check(run, "platform-concurrent-cas-append", () -> concurrentAppend(scope));
        check(run, "platform-idempotent-append", () -> idempotentAppend(scope));
        check(run, "platform-stale-day-version", () -> staleVersion(scope));
        check(run, "platform-utc-day-boundaries", () -> midnight(scope));
        check(run, "platform-delayed-utc-day-append", () -> delayedAppend(scope));
        for (var fault : Fault.values()) {
            check(run, "day-append-" + fault.name().toLowerCase(), () -> failedAppend(scope, fault));
            check(run, "card-pending-" + fault.name().toLowerCase(), () -> pendingCard(actor, fault));
            check(run, "card-ack-" + fault.name().toLowerCase(), () -> failedAck(actor, fault));
        }
        check(run, "card-field-changes-and-read-separation", () -> fieldChanges(actor));
        check(run, "card-read-failure-withholds-content", () -> readFailure(actor));
        check(run, "restart-pending-fixture", () -> restartFixture(actor));
        lastReport = run.report(true, Instant.now());
        return lastReport;
    }

    private void check(Run run, String name, Supplier<Map<String, Object>> test) {
        Instant started = Instant.now();
        try {
            var result = test.get();
            run.checks.add(new Check(name, true, started, Instant.now(), result, null, null));
            lastReport = run.report(false, null);
        } catch (RuntimeException error) {
            run.checks.add(new Check(name, false, started, Instant.now(), Map.of(),
                error.getClass().getName(), causes(error)));
            lastReport = run.report(false, Instant.now());
            throw new ProbeFailure(lastReport, error);
        }
    }

    private Map<String, Object> firstDay(Fixture fixture) {
        LocalDate day = unusedDay();
        var first = event(fixture, day, "first");
        var second = event(fixture, day, "second");
        done(Mono.when(writer(client, day).append(first),
            writer(client, day).append(second)));
        var saved = day(day);
        ensure(saved.getSpec().entries().size() == 2 && occurrences(first) == 1 && occurrences(second) == 1,
            "并发创建同一自然日丢失或重复了条目");
        return evidence(fixture, "date", day.toString(), "documentId", saved.getMetadata().getName(),
            "entries", 2, "independentServiceInstances", 2);
    }

    private Map<String, Object> concurrentAppend(Fixture fixture) {
        LocalDate day = unusedDay();
        done(writer(client, day).append(event(fixture, day, "seed")));
        var conflicts = new AtomicInteger();
        var concurrentClient = concurrentFetches(day, 4, conflicts);
        List<AuditEvent> events = java.util.stream.IntStream.range(0, 4)
            .mapToObj(i -> event(fixture, day, "concurrent-" + i)).toList();
        done(Mono.when(events.stream().map(item -> writer(concurrentClient, day)
            .append(item)).toList()));
        ensure(day(day).getSpec().entries().size() == 5
            && events.stream().allMatch(item -> occurrences(item) == 1),
            "CAS 并发追加没有保存完整的五条审计");
        ensure(conflicts.get() > 0, "并发探针没有触发实际 Halo 乐观锁冲突");
        return evidence(fixture, "date", day.toString(), "entries", 5,
            "independentServiceInstances", 4, "observedOptimisticConflicts", conflicts.get());
    }

    private ReactiveExtensionClient concurrentFetches(LocalDate day, int participants,
                                                       AtomicInteger conflicts) {
        String targetName = day(day).getMetadata().getName();
        var arrived = new AtomicInteger();
        var gate = Sinks.<Void>one();
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                Object result = invoke(method, args);
                if (method.getName().equals("fetch") && args.length == 2 && args[0] == DailyAudit.class
                    && args[1].equals(targetName)) {
                    return ((Mono<?>) result).flatMap(value -> {
                        int position = arrived.incrementAndGet();
                        if (position == participants) {
                            gate.tryEmitEmpty();
                        }
                        return position <= participants ? gate.asMono().thenReturn(value) : Mono.just(value);
                    });
                }
                if (method.getName().equals("update") && args[0] instanceof DailyAudit) {
                    return ((Mono<?>) result).doOnError(OptimisticLockingFailureException.class,
                        error -> conflicts.incrementAndGet());
                }
                return result;
            });
    }

    private Map<String, Object> idempotentAppend(Fixture fixture) {
        LocalDate day = unusedDay();
        var event = event(fixture, day, "same-event");
        done(Mono.when(writer(client, day).append(event),
            writer(client, day).append(event)));
        done(writer(client, day).append(event));
        var changed = new AuditEvent(event.id(), event.occurredAt(), event.actor(), event.callsignId(),
            event.resource(), event.objectId(), "DIFFERENT_ACTION", event.changes());
        expectStatus(409, () -> done(writer(client, day).append(changed)));
        ensure(occurrences(event) == 1, "相同事件重试产生重复记录");
        return evidence(fixture, "date", day.toString(), "eventId", event.id(), "occurrences", 1,
            "differentPayloadStatus", 409);
    }

    private Map<String, Object> staleVersion(Fixture fixture) {
        LocalDate day = unusedDay();
        done(writer(client, day).append(event(fixture, day, "seed")));
        var stale = day(day);
        done(writer(client, day).append(event(fixture, day, "next")));
        var error = expect(OptimisticLockingFailureException.class, () -> await(client.update(stale)));
        ensure(day(day).getSpec().entries().size() == 2, "过期版本覆盖了已追加的审计");
        return evidence(fixture, "date", day.toString(), "entries", 2,
            "failureType", error.getClass().getName());
    }

    private Map<String, Object> midnight(Fixture fixture) {
        LocalDate firstDay = unusedDay();
        while (await(AuditProbeSupport.shards(client, firstDay.plusDays(1)).hasElements())) {
            firstDay = unusedDay();
        }
        Instant before = firstDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().minusSeconds(1);
        Instant after = before.plusSeconds(1);
        var first = event(fixture, before, "before-midnight");
        var second = event(fixture, after, "after-midnight");
        done(writer(client, first.occurredAt()).append(first));
        done(writer(client, second.occurredAt()).append(second));
        ensure(AuditWriter.dayOf(before).equals(firstDay)
            && AuditWriter.dayOf(after).equals(firstDay.plusDays(1))
            && day(firstDay).getSpec().entries().equals(List.of(first))
            && day(firstDay.plusDays(1)).getSpec().entries().equals(List.of(second)),
            "UTC 自然日午夜前后没有分别归入两个日文档");
        var shanghaiBefore = event(fixture,
            firstDay.atTime(15, 59, 59).toInstant(ZoneOffset.UTC), "before-shanghai-midnight");
        var shanghaiAfter = event(fixture,
            firstDay.atTime(16, 0).toInstant(ZoneOffset.UTC), "after-shanghai-midnight");
        done(writer(client, shanghaiBefore.occurredAt()).append(shanghaiBefore));
        done(writer(client, shanghaiAfter.occurredAt()).append(shanghaiAfter));
        ensure(day(firstDay).getSpec().entries().equals(List.of(first, shanghaiBefore, shanghaiAfter))
            && day(firstDay.plusDays(1)).getSpec().entries().equals(List.of(second)),
            "上海午夜不应改变 UTC 归档日期");
        return evidence(fixture, "zone", AuditWriter.ZONE.toString(), "before", before.toString(),
            "after", after.toString(), "firstDate", firstDay.toString(),
            "secondDate", firstDay.plusDays(1).toString(), "shanghaiMidnightKeepsUtcDay", true);
    }

    private Map<String, Object> delayedAppend(Fixture fixture) {
        LocalDate originalDay = unusedDay();
        while (await(AuditProbeSupport.shards(client, originalDay.plusDays(1)).hasElements())) {
            originalDay = unusedDay();
        }
        var pending = event(fixture, originalDay.atTime(23, 59, 59).toInstant(ZoneOffset.UTC),
            "delayed-original-day");
        var faulty = failingClient(value -> value instanceof DailyAudit, Fault.BEFORE_WRITE);
        expectStatus(503, () -> done(writer(faulty, pending.occurredAt()).append(pending)));
        ensure(occurrences(pending) == 0, "提交前故障不应产生原事件");
        Instant recordedAt = originalDay.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        var nextDay = event(fixture, recordedAt, "next-utc-day");
        var service = writer(client, recordedAt);
        done(service.append(nextDay));
        done(service.append(pending));
        done(service.append(pending));
        ensure(!await(AuditProbeSupport.shards(client, originalDay).hasElements())
            && day(originalDay.plusDays(1)).getSpec().entries().equals(List.of(nextDay, pending.withRecordedAt(recordedAt))),
            "迟到补记应按写入日追加、保留原操作内容，同日重试不能重复");
        return evidence(fixture, "eventId", pending.id(), "occurredAt", pending.occurredAt().toString(),
            "originalDate", originalDay.toString(), "writeDate", originalDay.plusDays(1).toString(),
            "occurrencesAfterRetry", occurrences(originalDay.plusDays(1), pending.id()));
    }

    private Map<String, Object> failedAppend(Fixture fixture, Fault fault) {
        var event = event(fixture, unusedDay(), "append-fault");
        var faulty = failingClient(value -> value instanceof DailyAudit, fault);
        expectStatus(503, () -> done(writer(faulty, event.occurredAt()).append(event)));
        long atFailure = occurrences(event);
        ensure(atFailure == (fault == Fault.AFTER_COMMIT ? 1 : 0), "审计故障点与数据库持久结果不符");
        done(writer(client, event.occurredAt()).append(event));
        ensure(occurrences(event) == 1, "审计重试丢失或重复事件");
        return evidence(fixture, "fault", fault.name(), "eventId", event.id(),
            "date", AuditWriter.dayOf(event.occurredAt()).toString(), "occurrencesAtFailure", atFailure,
            "occurrencesAfterRetry", 1);
    }

    private Map<String, Object> pendingCard(Actor actor, Fault fault) {
        var fixture = fixture(actor, "pending-" + fault.name().toLowerCase(), 2);
        var command = command(fixture);
        String cardId = cardId(fixture, command);
        var faulty = services(failingClient(value -> value instanceof DailyAudit, fault));
        var failure = expectStatus(503, () -> await(faulty.cards().create(actor, fixture.callsignId(), command)));
        var persisted = await(client.fetch(Card.class, cardId).switchIfEmpty(Mono.error(
            new IllegalStateException("预期业务已保存后日审计失败，但 Card 不存在；创建失败链：" + causes(failure)))));
        var pending = persisted.getPendingAudit();
        ensure(pending != null, "业务已写入而审计失败时缺少持久待办证据");
        ensure(await(faulty.cards().status(actor, fixture.callsignId(), cardId)).auditPending(),
            "受控状态入口未显示待补审计");
        expectStatus(409, () -> await(faulty.cards().release(actor, fixture.callsignId(), cardId,
            new CardModels.ChangeCard(persisted.getMetadata().getVersion()))));
        long atFailure = occurrences(pending);
        ensure(atFailure == (fault == Fault.AFTER_COMMIT ? 1 : 0), "卡片待审计故障点与日文档不符");
        var recovered = services(client);
        var retried = await(recovered.cards().retryAudit(actor, fixture.callsignId(), cardId));
        var retriedAgain = await(recovered.cards().retryAudit(actor, fixture.callsignId(), cardId));
        ensure(!retried.auditPending() && retried.equals(retriedAgain) && occurrences(pending) == 1,
            "补记审计没有幂等收口");
        var after = await(client.get(Card.class, cardId));
        ensure(persisted.getSpec().equals(after.getSpec()), "审计补记改写了业务当前值或人员时间");
        return evidence(fixture, "fault", fault.name(), "cardId", cardId, "eventId", pending.id(),
            "occurrencesAtFailure", atFailure, "occurrencesAfterRetry", 1,
            "newBusinessWhilePendingStatus", 409, "businessFieldsUnchangedByRetry", true,
            "injectedFailure", causes(failure));
    }

    private Map<String, Object> failedAck(Actor actor, Fault fault) {
        var fixture = fixture(actor, "ack-" + fault.name().toLowerCase(), 2);
        var command = command(fixture);
        String cardId = cardId(fixture, command);
        var faulty = services(failingClient(value -> value instanceof Card card
            && card.getPendingAudit() == null, fault));
        expectStatus(503, () -> await(faulty.cards().create(actor, fixture.callsignId(), command)));
        var persisted = await(client.get(Card.class, cardId));
        boolean pendingAtFailure = persisted.getPendingAudit() != null;
        ensure(pendingAtFailure == (fault == Fault.BEFORE_WRITE), "ACK 故障点与实际 pending 状态不符");
        String eventId = cardId + ":create";
        LocalDate date = AuditWriter.dayOf(persisted.getSpec().createdAt());
        ensure(occurrences(date, eventId) == 1, "ACK 失败前未持久保存审计");
        var recovered = services(client);
        var retried = await(recovered.cards().retryAudit(actor, fixture.callsignId(), cardId));
        ensure(!retried.auditPending() && occurrences(date, eventId) == 1,
            "ACK 失败重试产生重复审计或未清除 pending");
        ensure(await(client.get(Card.class, cardId)).getSpec().equals(persisted.getSpec()),
            "ACK 重试改写业务资料");
        return evidence(fixture, "fault", fault.name(), "cardId", cardId, "eventId", eventId,
            "pendingAtFailure", pendingAtFailure, "occurrencesAfterRetry", 1,
            "recovery", "fresh service state; actual process restart is checked separately");
    }

    private Map<String, Object> fieldChanges(Actor actor) {
        var fixture = fixture(actor, "fields", 2);
        var services = services(client);
        var created = await(services.cards().create(actor, fixture.callsignId(), command(fixture)));
        var deleted = await(services.cards().softDelete(actor, fixture.callsignId(), created.cardId(),
            new CardModels.ChangeCard(created.version())));
        var released = await(services.cards().release(actor, fixture.callsignId(), created.cardId(),
            new CardModels.ChangeCard(deleted.version())));
        var before = await(client.get(Card.class, created.cardId()));
        var content = await(services.cards().get(actor, fixture.callsignId(), created.cardId()));
        var after = await(client.get(Card.class, created.cardId()));
        ensure(before.getSpec().equals(after.getSpec())
            && before.getMetadata().getVersion().equals(after.getMetadata().getVersion())
            && content.equals(released), "重要读取改写业务资料或存储版本");
        var events = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(created.createdAt()))).stream()
            .filter(event -> event.objectId().equals(created.cardId())).toList();
        ensure(events.stream().filter(event -> event.action().equals("CREATE")).count() == 1
            && events.stream().filter(event -> event.action().equals("SOFT_DELETE")
                && event.changes().contains(new AuditEvent.Change("deleted", "false", "true"))).count() == 1
            && events.stream().filter(event -> event.action().equals("RELEASE")
                && event.changes().contains(new AuditEvent.Change("released", "false", "true"))).count() == 1
            && events.stream().filter(event -> event.action().equals("READ_CONTENT")).count() == 1,
            "写入、字段前后值或重要读取事件缺失");
        return evidence(fixture, "cardId", created.cardId(), "actions",
            events.stream().map(AuditEvent::action).toList(), "readChangedBusinessOrVersion", false);
    }

    private Map<String, Object> readFailure(Actor actor) {
        var fixture = fixture(actor, "read-failure", 2);
        var created = await(services(client).cards().create(actor, fixture.callsignId(), command(fixture)));
        var before = await(client.get(Card.class, created.cardId()));
        var faulty = services(failingClient(value -> value instanceof DailyAudit, Fault.BEFORE_WRITE));
        expectStatus(503, () -> await(faulty.cards().get(actor, fixture.callsignId(), created.cardId())));
        var after = await(client.get(Card.class, created.cardId()));
        ensure(before.getSpec().equals(after.getSpec())
            && before.getMetadata().getVersion().equals(after.getMetadata().getVersion()),
            "失败读取修改了 Card");
        var events = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(created.createdAt()))).stream()
            .filter(event -> event.objectId().equals(created.cardId()) && event.action().equals("READ_CONTENT"))
            .count();
        ensure(events == 0, "写前失败仍写入了读取事件");
        ensure(await(faulty.cards().status(actor, fixture.callsignId(), created.cardId())).cardId()
            .equals(created.cardId()), "审计失败阻断了不含完整内容的状态回读");
        return evidence(fixture, "cardId", created.cardId(), "readStatus", 503,
            "readEvents", 0, "businessFieldsAndVersionUnchanged", true, "statusReadAvailable", true);
    }

    private Map<String, Object> restartFixture(Actor actor) {
        var fixture = fixture(actor, "actual-restart", 2);
        var command = command(fixture);
        String cardId = cardId(fixture, command);
        var faulty = services(failingClient(value -> value instanceof DailyAudit, Fault.BEFORE_WRITE));
        expectStatus(503, () -> await(faulty.cards().create(actor, fixture.callsignId(), command)));
        var card = await(client.get(Card.class, cardId));
        var pending = card.getPendingAudit();
        ensure(pending != null && occurrences(pending) == 0, "未创建可用于真实重启恢复的待办样本");
        return evidence(fixture, "cardId", cardId, "requestId", command.requestId(),
            "qsoId", command.qsoIds().getFirst(), "version", card.getMetadata().getVersion(),
            "eventId", pending.id(), "eventDate", AuditWriter.dayOf(pending.occurredAt()).toString(),
            "createdBy", card.getSpec().createdBy(), "createdAt", card.getSpec().createdAt().toString(),
            "updatedBy", card.getSpec().updatedBy(), "updatedAt", card.getSpec().updatedAt().toString(),
            "pendingLeftForActualRestart", true);
    }

    private ReactiveExtensionClient failingClient(Predicate<Object> matches, Fault fault) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = (method.getName().equals("create") || method.getName().equals("update"))
                    && args.length == 1 && matches.test(args[0]) && armed.compareAndSet(true, false);
                if (intercept && fault == Fault.BEFORE_WRITE) {
                    return Mono.error(new IllegalStateException("M0 audit probe: failure before DB write"));
                }
                Object result = invoke(method, args);
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M0 audit probe: acknowledgement lost after actual commit"))) : result;
            });
    }

    private Object invoke(java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(client, args);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }

    private Fixture fixture(Actor actor, String name, long available) {
        var instance = await(callsigns.create(actor,
            new ApiModels.CreateInstance(requestId(), "M0-AUDIT-" + name)));
        var services = services(client);
        var design = await(services.stock().createDesign(actor, instance.callsignId(),
            new StockModels.CreateDesign(requestId(), "M0 审计探针卡款", null, new com.bi1kbu.qsl.card.CardDesign.Usages(true, false, false), null, true, 1L, available)));

        return new Fixture(actor, instance.callsignId(), design.cardDesignId());
    }

    private CardModels.CreateCard command(Fixture fixture) {
        var qso = await(qsoService().create(fixture.actor(), fixture.callsignId(),
            new ApiModels.CreateQso(requestId(), "2026-10-18", "12:00", "M0-AUDIT", "BG4ABC",
                "SSB", "20m", "14.25", "北京", null, null, "审计探针原始邮寄地址", null,
            null, null, null, null, null, null, null, null, null, null)));
        return new CardModels.CreateCard(requestId(), fixture.designId(), List.of(qso.qsoId()));
    }

    private Services services(ReactiveExtensionClient target) {
        var operations = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var stock = new StockService(target, callsigns, operations, new com.bi1kbu.qsl.audit.AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(target), new com.bi1kbu.qsl.application.ApplicationReservations(target));
        return new Services(stock, new CardService(target, callsigns, stock, operations,
            new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())), new com.bi1kbu.qsl.card.CardImageService(target), com.bi1kbu.qsl.qso.QsoProbeSupport.readyOperations(), com.bi1kbu.qsl.received.ReceivedProbeSupport.readyOperations(), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty()));
    }

    private static String cardId(Fixture fixture, CardModels.CreateCard command) {
        return RequestIdentity.name("card", fixture.callsignId() + ":" + fixture.actor().username(),
            command.requestId());
    }

    private LocalDate unusedDay() {
        for (int attempt = 0; attempt < 20; attempt++) {
            LocalDate day = LocalDate.of(1900, 1, 1).plusDays(Math.floorMod(UUID.randomUUID().getLeastSignificantBits(),
                36_500));
            if (!await(AuditProbeSupport.shards(client, day).hasElements())) {
                return day;
            }
        }
        throw new IllegalStateException("无法为隔离探针选择尚不存在的历史自然日");
    }

    private AuditEvent event(Fixture fixture, LocalDate day, String action) {
        return event(fixture, day.atTime(12, 0).atZone(AuditWriter.ZONE).toInstant(), action);
    }

    private AuditEvent event(Fixture fixture, Instant time, String action) {
        return new AuditEvent("m0-audit-probe-" + requestId(), time, fixture.actor().username(),
            fixture.callsignId(), "Probe", "m0-audit-probe-" + requestId(), action, List.of()).withRecordedAt(time);
    }

    private AuditWriter writer(ReactiveExtensionClient target, LocalDate date) {
        return writer(target, date.atTime(12, 0).toInstant(ZoneOffset.UTC));
    }

    private AuditWriter writer(ReactiveExtensionClient target, Instant recordedAt) {
        return new AuditWriter(target, new AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()), java.time.Clock.fixed(recordedAt, ZoneOffset.UTC));
    }

    private DailyAudit day(LocalDate date) {
        return await(AuditProbeSupport.shards(client, date).single());
    }

    private long occurrences(AuditEvent event) {
        return occurrences(AuditWriter.dayOf(event.occurredAt()), event.id());
    }

    private long occurrences(LocalDate date, String eventId) {
        return await(AuditProbeSupport.entries(client, date)
            .map(entries -> entries.stream()
                .filter(event -> event.id().equals(eventId)).count()));
    }

    private static <T> T await(Mono<T> operation) {
        T result = operation.block(WAIT);
        if (result == null) {
            throw new IllegalStateException("平台探针操作未返回预期结果");
        }
        return result;
    }

    private static void done(Mono<Void> operation) {
        operation.block(WAIT);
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

    private static ResponseStatusException expectStatus(int status, Runnable action) {
        var error = expect(ResponseStatusException.class, action);
        ensure(error.getStatusCode().value() == status,
            "预期 HTTP " + status + "，实际 " + error.getStatusCode().value() + "：" + error.getReason());
        return error;
    }

    private static String causes(Throwable error) {
        var parts = new ArrayList<String>();
        for (Throwable current = error; current != null && parts.size() < 12; current = current.getCause()) {
            parts.add(current.getClass().getName() + ": " + current.getMessage());
        }
        return String.join(" <- ", parts);
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static Map<String, Object> evidence(Fixture fixture, Object... values) {
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("callsignId", fixture.callsignId());
        evidence.put("designId", fixture.designId());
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
            return new Report(id,
                "Halo 2.23.2 single-instance real Extension audit probe; service recovery is not a process restart",
                actor.username(), startedAt, finishedAt, passed, List.copyOf(checks));
        }
    }

    private static final class ProbeFailure extends RuntimeException {
        private final Report report;

        private ProbeFailure(Report report, RuntimeException cause) {
            super("M0 日审计平台探针失败：" + report.checks().getLast().name(), cause);
            this.report = report;
        }
    }
}
