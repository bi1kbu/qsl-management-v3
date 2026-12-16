package com.bi1kbu.qsl.received;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardImageService;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.card.ReceivedCardLinks;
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
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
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
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** Explicit halo-test-JAR checks; never included in the ordinary plugin or run against existing fixtures. */
@Component
public class M5ReceivedProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M5ReceivedProbeEndpoint(AccessControl access, ReactiveExtensionClient client, CallsignService callsigns) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm5receivedprobe.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator(request).flatMap(actor -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "收到实物探针正在执行"));
                }
                return Mono.fromCallable(() -> verify(actor)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report));
            }))
            .GET("/result", request -> administrator(request).flatMap(actor -> {
                var report = lastReport;
                return report == null ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无收到实物探针结果"))
                    : json(report.passed() ? HttpStatus.OK : HttpStatus.INTERNAL_SERVER_ERROR, report);
            })).build();
    }

    private Mono<Actor> administrator(ServerRequest request) {
        if (request.uri().getPort() != 8091 && request.uri().getPort() != 8092) {
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在8091/8092测试实例可用"));
        }
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "收到实物探针仅允许超级管理员执行和查看")));
    }

    private Report verify(Actor actor) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        check(checks, "long-sequence-sorts-numerically", () -> numericOrder(actor));
        check(checks, "instance-number-unique-including-soft-deletion", () -> uniqueNumbers(actor));
        check(checks, "nullable-current-and-historical-images-persist", () -> imageSchema(actor));
        check(checks, "real-version-conflict-preserves-newer-record", () -> versionConflict(actor));
        check(checks, "manual-audit-recovery-preserves-original-event", () -> auditRecovery(actor));
        for (var fault : Fault.values()) {
            check(checks, "received-write-" + fault.name().toLowerCase(), () -> uncertainWrite(actor, fault));
        }
        lastReport = new Report(UUID.randomUUID().toString(), started, Instant.now(),
            "Fresh BI1M503P instances; real Halo storage; fault recovery rebuilds local services/gates in the same JVM, not an actual restart",
            checks.stream().allMatch(Check::passed), List.copyOf(checks));
        return lastReport;
    }

    private void check(List<Check> checks, String name, Supplier<Map<String, Object>> action) {
        try { checks.add(new Check(name, true, action.get(), null, null)); }
        catch (RuntimeException error) {
            // Do not return native exceptions that may embed complete stored business documents.
            checks.add(new Check(name, false, Map.of(), error.getClass().getName(),
                error instanceof ProbeFailure ? error.getMessage() : "Unexpected isolated Halo operation failure"));
        }
    }

    private Map<String, Object> numericOrder(Actor actor) {
        var fixture = fixture(actor);
        for (long sequence : new long[] {9, 10, 999999, 1000000}) {
            await(client.create(raw(fixture, sequence)));
        }
        var options = scope(fixture);
        var asc = await(client.listBy(ReceivedItem.class, options,
            PageRequestImpl.of(1, 10, Sort.by(Sort.Order.asc("spec.sequence")))));
        var desc = await(client.listBy(ReceivedItem.class, options,
            PageRequestImpl.of(1, 10, Sort.by(Sort.Order.desc("spec.sequence")))));
        ensure(asc.getItems().stream().map(value -> value.getSpec().sequence()).toList()
            .equals(List.of(9L, 10L, 999999L, 1000000L)), "Long序号升序出现字符串排序结果");
        ensure(desc.getItems().stream().map(value -> value.getSpec().sequence()).toList()
            .equals(List.of(1000000L, 999999L, 10L, 9L)), "Long序号降序出现字符串排序结果");
        var deletedMax = await(client.get(ReceivedItem.class, desc.getItems().getFirst().getMetadata().getName()));
        deletedMax.setSoftDeleted(true);
        await(client.update(deletedMax));
        var created = await(services(client).service().create(actor, fixture.id(), command()));
        ensure(created.sequence() == 1000001L && created.number().equals("R-1000001"),
            "发号未包含软删最大序号或六位边界后发生截断");
        return Map.of("numericBoundaries", List.of(9, 10, 999999, 1000000),
            "nextAfterSoftDeletedMaximum", created.sequence());
    }

    private Map<String, Object> uniqueNumbers(Actor actor) {
        var first = fixture(actor);
        var original = await(client.create(raw(first, 1)));
        var duplicate = raw(first, 1);
        expect(DuplicateKeyException.class, () -> await(client.create(duplicate)));
        ensure(!await(client.fetch(ReceivedItem.class, duplicate.getMetadata().getName()).hasElement()),
            "唯一冲突仍保存了第二份实物记录");
        original.setSoftDeleted(true);
        await(client.update(original));
        expect(DuplicateKeyException.class, () -> await(client.create(raw(first, 1))));
        var other = fixture(actor);
        await(client.create(raw(other, 1)));
        ensure(await(client.countBy(ReceivedItem.class, scope(first))) == 1
            && await(client.countBy(ReceivedItem.class, scope(other))) == 1,
            "软删编号被复用或不同实例不能使用相同序号");
        return Map.of("duplicateActiveRejected", true, "duplicateSoftDeletedRejected", true, "distinctScopes", 2);
    }

    private Map<String, Object> imageSchema(Actor actor) {
        var fixture = fixture(actor);
        var value = raw(fixture, 1);
        var front = new ReceivedImage("m503p-image-" + UUID.randomUUID(), "/upload/m503p-front.png",
            "probe-front.png", ReceivedImage.Side.FRONT, null);
        var history = new ReceivedImage("m503p-image-" + UUID.randomUUID(), "/upload/m503p-history.png",
            "probe-history.png", ReceivedImage.Side.BACK, null);
        value.setImages(List.of(front));
        value.setImageHistory(List.of(history));
        String storedJson = JsonUtils.objectToJson(value);
        var tree = await(Mono.fromCallable(() -> JsonUtils.mapper().readTree(storedJson)));
        ensure(tree.path("images").path(0).has("purpose") && tree.path("images").path(0).path("purpose").isNull()
            && tree.path("imageHistory").path(0).has("purpose") && tree.path("imageHistory").path(0).path("purpose").isNull(),
            "图片用途未按实际空值序列化");
        await(client.create(JsonUtils.jsonToObject(storedJson, ReceivedItem.class)));
        var loaded = await(client.get(ReceivedItem.class, value.getMetadata().getName()));
        ensure(loaded.getSpec().equals(value.getSpec()) && loaded.getImages().equals(List.of(front))
            && loaded.getImageHistory().equals(List.of(history)), "真实存储回读改变图片原始引用、文件名或空用途");
        for (var image : List.of(front, history)) {
            ensure(await(client.countBy(ReceivedItem.class, ListOptions.builder()
                .andQuery(equal("imageAttachmentNames", image.attachmentName())).build())) == 1,
                "当前或历史图片稳定引用未进入真实索引");
        }
        return Map.of("currentImages", 1, "historicalImages", 1, "nullablePurposePreserved", true,
            "syntheticReferencesOnly", true);
    }

    private Map<String, Object> versionConflict(Actor actor) {
        var fixture = fixture(actor);
        var value = await(client.create(raw(fixture, 1)));
        var stale = JsonUtils.jsonToObject(JsonUtils.objectToJson(value), ReceivedItem.class);
        value.setSpec(edited(value.getSpec(), "newer persisted value"));
        var winner = await(client.update(value));
        stale.setSpec(edited(stale.getSpec(), "stale attempt"));
        expect(OptimisticLockingFailureException.class, () -> await(client.update(stale)));
        var current = await(client.get(ReceivedItem.class, value.getMetadata().getName()));
        ensure(current.getSpec().equals(winner.getSpec())
            && current.getMetadata().getVersion().equals(winner.getMetadata().getVersion()),
            "真实版本冲突覆盖了更新结果");
        return Map.of("realVersionConflictRejected", true, "newerFactsPreserved", true);
    }

    private Map<String, Object> auditRecovery(Actor actor) {
        var fixture = fixture(actor);
        var input = command();
        String id = itemId(fixture, input);
        var failing = services(auditAcknowledgementLost());
        expectStatus(503, () -> await(failing.service().create(actor, fixture.id(), input)));
        var pending = await(client.get(ReceivedItem.class, id));
        var event = pending.getPendingAudit();
        ensure(event != null && event.action().equals("CREATE"), "审计回执丢失后未保留原事件");
        var recovered = services(client);
        await(recovered.service().retryAudit(actor, fixture.id(), id));
        var first = await(recovered.service().status(actor, fixture.id(), id));
        await(recovered.service().retryAudit(actor, fixture.id(), id));
        var second = await(recovered.service().status(actor, fixture.id(), id));
        var current = await(client.get(ReceivedItem.class, id));
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(event.occurredAt())));
        var matching = auditEntries.stream().filter(row -> row.id().equals(event.id())).toList();
        ensure(current.getPendingAudit() == null && current.getSpec().equals(pending.getSpec())
            && matching.stream().map(value -> value.withRecordedAt(null)).toList().equals(List.of(event.withRecordedAt(null))) && first.equals(second), "手动补记重写原操作者时间、重复事件或业务内容");
        return Map.of("sameJvmServiceRecreation", true, "manualRetryPreservedActorAndTime", true,
            "originalEventCount", matching.size(), "repeatRetryUnchanged", true);
    }

    private Map<String, Object> uncertainWrite(Actor actor, Fault fault) {
        var fixture = fixture(actor);
        var input = command();
        String id = itemId(fixture, input);
        var failed = services(failingReceivedWrite(fault));
        expectStatus(503, () -> await(failed.service().create(actor, fixture.id(), input)));
        expectStatus(503, () -> await(failed.service().create(actor, fixture.id(), input)));
        expectStatus(503, () -> await(failed.gate().run(() -> client.countBy(ReceivedItem.class, scope(fixture)))));
        boolean present = await(client.fetch(ReceivedItem.class, id).hasElement());
        ensure(present == (fault == Fault.AFTER_COMMIT), "确定ID回读结果不符合真实故障注入位置");
        ReceivedItem persisted = present ? await(client.get(ReceivedItem.class, id)) : null;
        if (present) { ensure(await(failed.service().status(actor, fixture.id(), id)).auditPending(), "直接状态读取丢失待补事实"); }
        else { expectStatus(404, () -> await(failed.service().status(actor, fixture.id(), id))); }
        var localCardGate = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        localCardGate.indexesReady();
        ensure(await(localCardGate.run(() -> client.countBy(Card.class, scope(fixture)))) == 0,
            "Received局部门控故障影响了独立Card门控或制造卡片");
        var recovered = services(client);
        var result = await(recovered.service().create(actor, fixture.id(), input));
        var replay = await(recovered.service().create(actor, fixture.id(), input));
        ensure(result.equals(replay) && result.id().equals(id) && result.sequence() == 1L
            && await(client.countBy(ReceivedItem.class, scope(fixture))) == 1,
            "同JVM新服务回放原请求产生重复对象或重新发号");
        if (persisted != null) {
            ensure(await(client.get(ReceivedItem.class, id)).getSpec().equals(persisted.getSpec()),
                "提交后恢复修改了原业务身份或时间");
        }
        return Map.of("faultPosition", fault.name(), "persistedAtFailure", present,
            "receivedGatePaused", true, "independentLocalCardGateAvailable", true,
            "recoveredObjects", 1, "sameRequestNumberPreserved", true, "sameJvmServiceRecreation", true);
    }

    private ReactiveExtensionClient failingReceivedWrite(Fault fault) {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = method.getName().equals("create") && args != null && args.length == 1
                    && args[0] instanceof ReceivedItem && armed.compareAndSet(true, false);
                if (intercept && fault == Fault.BEFORE_WRITE) {
                    return Mono.error(new IllegalStateException("M503 probe: before ReceivedItem write"));
                }
                Object result;
                try { result = method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M503 probe: acknowledgement lost after real ReceivedItem commit"))) : result;
            });
    }

    private ReactiveExtensionClient auditAcknowledgementLost() {
        var armed = new AtomicBoolean(true);
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                boolean intercept = (method.getName().equals("create") || method.getName().equals("update"))
                    && args != null && args.length == 1 && args[0] instanceof DailyAudit && armed.compareAndSet(true, false);
                Object result;
                try { result = method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
                return intercept ? ((Mono<?>) result).flatMap(saved -> Mono.error(
                    new IllegalStateException("M503 probe: acknowledgement lost after real DailyAudit commit"))) : result;
            });
    }

    private Fixture fixture(Actor actor) {
        return new Fixture(actor, await(callsigns.create(actor,
            new ApiModels.CreateInstance(UUID.randomUUID().toString(), "BI1M503P"))).callsignId());
    }

    private Services services(ReactiveExtensionClient target) {
        var gate = new ReceivedOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        gate.indexesReady();
        var cardGate = new CardOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        cardGate.indexesReady();
        return new Services(new ReceivedService(target, callsigns, gate, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())),
            new ReceivedImages(target, new CardImageService(target)), cardGate,
            new ReceivedCardLinks(target, callsigns), (mailActor, mailEvent) -> reactor.core.publisher.Mono.empty()), gate);
    }

    private static ReceivedItem raw(Fixture fixture, long sequence) {
        var value = new ReceivedItem();
        value.setMetadata(RequestIdentity.metadata("m503p-received-" + UUID.randomUUID()));
        Instant now = Instant.now();
        value.setSpec(new ReceivedItem.Spec(fixture.id(), sequence, fields("fixture"),
            fixture.actor().username(), now, fixture.actor().username(), now));
        value.setCreationDigest("m503p-raw-" + UUID.randomUUID());
        return value;
    }

    private static ReceivedItem.Spec edited(ReceivedItem.Spec before, String note) {
        return new ReceivedItem.Spec(before.callsignId(), before.sequence(), fields(note),
            before.createdBy(), before.createdAt(), before.updatedBy(), Instant.now());
    }

    private static ReceivedFields fields(String note) {
        return new ReceivedFields(ReceivedItem.Kind.OTHER, null, "2026-10-27", "M503 probe", note);
    }

    private static ReceivedModels.Create command() {
        return new ReceivedModels.Create(UUID.randomUUID().toString(), fields("isolated service check"), List.of());
    }

    private static String itemId(Fixture fixture, ReceivedModels.Create command) {
        return RequestIdentity.name("received-item", fixture.id() + ":" + fixture.actor().username(), command.requestId());
    }

    private static ListOptions scope(Fixture fixture) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", fixture.id())).build();
    }

    private static <T> T await(Mono<T> operation) {
        T result = operation.block(WAIT);
        if (result == null) { throw new ProbeFailure("平台探针操作未返回预期结果"); }
        return result;
    }

    private static void expectStatus(int expected, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "服务返回状态与故障预期不一致");
            return;
        }
        throw new ProbeFailure("预期服务拒绝，但操作成功");
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable action) {
        try { action.run(); }
        catch (RuntimeException error) {
            ensure(expected.isInstance(error), "平台拒绝类型与预期不一致");
            return;
        }
        throw new ProbeFailure("预期平台拒绝，但操作成功");
    }

    private static void ensure(boolean condition, String message) {
        if (!condition) { throw new ProbeFailure(message); }
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }

    private enum Fault { BEFORE_WRITE, AFTER_COMMIT }
    private record Fixture(Actor actor, String id) { }
    private record Services(ReceivedService service, ReceivedOperations gate) { }
    private static class ProbeFailure extends IllegalStateException {
        ProbeFailure(String message) { super(message); }
    }
    public record Check(String name, boolean passed, Map<String, Object> evidence, String errorType, String error) { }
    public record Report(String runId, Instant startedAt, Instant finishedAt, String scope, boolean passed, List<Check> checks) { }
}
