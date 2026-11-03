package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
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
import org.springframework.dao.OptimisticLockingFailureException;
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
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Real Extension failure checks; this endpoint is only included in the explicit halo-test JAR. */
@Component
public class M2GrantProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final String OWNER = "m701-probe-owner";
    private static final String TARGET = "m701-probe-target";
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M2GrantProbeEndpoint(ReactiveExtensionClient client, AccessControl access, CallsignService callsigns) {
        this.client = client;
        this.access = access;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslgrantprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(administrator -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "授权探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(administrator)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无授权探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "授权探针仅允许超管")));
    }

    private Report verify(Actor administrator) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        Actor owner = await(access.actorFor(OWNER));
        Actor target = await(access.actorFor(TARGET));
        check(checks, started, "fixture-accounts-current-native-roles", () -> {
            ensure(owner.callsignAdmin() && target.operator(), "测试账号角色不符合探针前提");
            return Map.of("ownerUsername", OWNER, "targetUsername", TARGET,
                "ownerCanCreate", true, "targetEligible", true);
        });
        check(checks, started, "grant-business-key-version-and-node-boundaries", () -> identity(owner, target));
        for (Action action : Action.values()) {
            for (Stage stage : Stage.values()) {
                for (boolean afterCommit : new boolean[] {false, true}) {
                    check(checks, started, action.name().toLowerCase() + "-" + stage.name().toLowerCase()
                        + (afterCommit ? "-after-commit" : "-before-write"),
                        () -> failure(owner, target, administrator, action, stage, afterCommit));
                }
            }
        }
        check(checks, started, "revoked-pending-audit-left-for-actual-restart", () -> pendingRestart(owner, target));
        lastReport = new Report(started, Instant.now(), true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> identity(Actor owner, Actor target) {
        String instanceId = instance(owner);
        var harness = harness(client);
        var command = command();
        var created = await(harness.grants().create(owner, instanceId, command));
        ensure(created.effective() && created.active() && !created.auditPending(), "共享创建未生效");
        ensure(created.grantId().equals(CallsignGrant.name(instanceId, TARGET)), "授权业务键不稳定");
        ensure(await(harness.grants().create(owner, instanceId, command)).equals(created), "创建重放改变结果");
        expectStatus(409, () -> await(harness.grants().create(owner, instanceId, command())));
        var raw = await(client.get(CallsignGrant.class, created.grantId()));
        ensure(raw.getSpec().accountCreatedAt() != null
            && raw.getSpec().roleRevision().equals(await(access.roleRevision(TARGET))), "账号或角色修订未绑定");
        ensure(count(instanceId) == 1, "同一实例与用户出现多份授权");
        await(harness.callsigns().requireOperation(target, instanceId, PermissionNode.P03));
        expectStatus(403, () -> await(harness.callsigns().requireOperation(target, instanceId, PermissionNode.P01)));
        expectStatus(403, () -> await(harness.callsigns().requireManagement(target, instanceId, PermissionNode.P03)));
        expectStatus(403, () -> await(harness.callsigns().requireAuditAccess(target, instanceId)));
        expectStatus(403, () -> await(harness.callsigns().requireGrantManager(target, instanceId)));
        var downgraded = await(harness.grants().edit(owner, instanceId, created.grantId(),
            new GrantModels.Edit(created.version(), true, CallsignGrant.Level.READ,
                CallsignGrant.Level.READ, CallsignGrant.Level.READ)));
        ensure(downgraded.version() > created.version(), "真实Extension版本未推进");
        await(harness.callsigns().requireAccessible(target, instanceId));
        expectStatus(403, () -> await(harness.callsigns().requireOperation(target, instanceId, PermissionNode.P03)));
        expectStatus(409, () -> await(harness.grants().edit(owner, instanceId, created.grantId(),
            new GrantModels.Edit(created.version(), true, CallsignGrant.Level.READ,
                CallsignGrant.Level.READ, CallsignGrant.Level.MANAGE))));
        try {
            await(client.update(raw));
            throw new AssertionFailure("Halo允许旧版本直接覆盖授权");
        } catch (OptimisticLockingFailureException expected) {
            ensure(await(client.get(CallsignGrant.class, created.grantId())).getMetadata().getVersion()
                .equals(downgraded.version()), "旧版本冲突改变真实存储");
        }
        var revoked = await(harness.grants().revoke(owner, instanceId, created.grantId(),
            new GrantModels.Revoke(downgraded.version())));
        ensure(!revoked.active() && !revoked.effective(), "撤销结果仍有效");
        expectStatus(403, () -> await(harness.callsigns().requireAccessible(target, instanceId)));
        ensure(await(harness.grants().create(owner, instanceId, command)).equals(revoked), "旧创建重放复活授权");
        var list = await(harness.grants().list(owner, instanceId, 1, 20));
        ensure(list.total() == 1 && list.items().size() == 1 && !list.items().getFirst().active(), "授权列表丢失撤销历史");
        ensure(count(instanceId) == 1, "调整或撤销复制了授权对象");
        return Map.of("callsignId", instanceId, "grantId", created.grantId(), "grantCount", 1,
            "initialVersion", created.version(), "finalVersion", revoked.version(),
            "sharedAdminCannotReadAudit", true, "oldCreateCannotReactivate", true);
    }

    private Map<String, Object> failure(Actor owner, Actor target, Actor administrator,
                                        Action action, Stage stage, boolean afterCommit) {
        String instanceId = instance(owner);
        var command = command();
        String grantId = CallsignGrant.name(instanceId, TARGET);
        var baseline = harness(client);
        var created = action == Action.REVOKE ? await(baseline.grants().create(owner, instanceId, command)) : null;
        var injection = new Injection(grantId, stage, afterCommit);
        var broken = harness(failing(injection));
        if (action == Action.CREATE) {
            expectStatus(503, () -> await(broken.grants().create(owner, instanceId, command)));
        } else {
            expectStatus(503, () -> await(broken.grants().revoke(owner, instanceId, grantId,
                new GrantModels.Revoke(created.version()))));
        }
        ensure(injection.fired().get(), "预定故障没有注入");
        var stored = await(client.fetch(CallsignGrant.class, grantId));
        boolean committed = stage != Stage.GRANT_WRITE || afterCommit;
        boolean ackCommitted = stage == Stage.ACK_WRITE && afterCommit;
        ensure((stored != null) == (action == Action.REVOKE || committed), "实际授权对象存在性不符");
        if (stored != null) {
            ensure(stored.getSpec().active() == (action == Action.CREATE || !committed), "实际授权状态不符");
            ensure((stored.getPendingAudit() != null) == (committed && !ackCommitted), "审计待补状态不符");
        }
        boolean readable = action == Action.CREATE ? committed : !committed;
        if (readable) { await(broken.callsigns().requireAccessible(target, instanceId)); }
        else { expectStatus(403, () -> await(broken.callsigns().requireAccessible(target, instanceId))); }
        // Reads above use direct fetch even when an unknown grant write has paused index operations.
        if (stage != Stage.AUDIT_WRITE) {
            expectStatus(503, () -> await(broken.grants().retryAudit(owner, instanceId, grantId)));
        }
        AuditEvent pending = stored == null ? null : stored.getPendingAudit();
        Instant originalAt = committed ? (action == Action.CREATE ? stored.getSpec().createdAt() : stored.getSpec().updatedAt()) : null;
        String originalActor = committed ? (action == Action.CREATE ? stored.getSpec().createdBy() : stored.getSpec().updatedBy()) : null;
        // These are known, controlled before/after-commit injections. A fresh queue only models
        // recovery after index rebuilding; pendingRestart() leaves a separate real restart case.
        var recovered = harness(client);
        GrantModels.GrantView finished;
        if (!committed) {
            finished = action == Action.CREATE ? await(recovered.grants().create(owner, instanceId, command))
                : await(recovered.grants().revoke(owner, instanceId, grantId, new GrantModels.Revoke(created.version())));
        } else {
            finished = await(recovered.grants().retryAudit(administrator, instanceId, grantId));
        }
        ensure(!finished.auditPending() && finished.active() == (action == Action.CREATE), "恢复后授权或审计状态错误");
        var current = await(client.get(CallsignGrant.class, grantId));
        String auditAction = action == Action.CREATE ? "GRANT_CREATE" : "GRANT_REVOKE";
        var matching = events(grantId, action == Action.CREATE ? current.getSpec().createdAt() : current.getSpec().updatedAt())
            .stream().filter(event -> event.action().equals(auditAction)).toList();
        ensure(matching.size() == 1, "实际日审计缺失或重复");
        var event = matching.getFirst();
        if (committed) {
            ensure(event.actor().equals(originalActor) && event.occurredAt().equals(originalAt), "补记覆盖原操作者或时间");
            if (pending != null) { ensure(event.withRecordedAt(null).equals(pending.withRecordedAt(null)), "补记没有保留原事件"); }
        }
        ensure(current.getSpec().createdBy().equals(OWNER) && current.getSpec().updatedBy().equals(OWNER), "补记者改写业务操作者");
        ensure(await(recovered.grants().create(owner, instanceId, command)).equals(finished), "旧创建重放改变最新授权");
        ensure(count(instanceId) == 1, "故障重试产生多份授权");
        return Map.of("callsignId", instanceId, "grantId", grantId, "mutationCommitted", committed,
            "directReadAllowed", readable, "targetActionEvents", 1,
            "originalActorAndTimePreserved", true, "freshQueueModelsIndexRebuild", stage != Stage.AUDIT_WRITE);
    }

    private Map<String, Object> pendingRestart(Actor owner, Actor target) {
        String instanceId = instance(owner);
        var command = command();
        var created = await(harness(client).grants().create(owner, instanceId, command));
        var injection = new Injection(created.grantId(), Stage.AUDIT_WRITE, false);
        expectStatus(503, () -> await(harness(failing(injection)).grants().revoke(owner, instanceId,
            created.grantId(), new GrantModels.Revoke(created.version()))));
        var stored = await(client.get(CallsignGrant.class, created.grantId()));
        ensure(!stored.getSpec().active() && stored.getPendingAudit() != null, "重启样本未保留已撤权待补状态");
        expectStatus(403, () -> await(callsigns.requireAccessible(target, instanceId)));
        AuditEvent pending = stored.getPendingAudit();
        ensure(events(created.grantId(), pending.occurredAt()).stream()
            .noneMatch(event -> event.action().equals("GRANT_REVOKE")), "重启样本撤销审计已经补记");
        return Map.of("callsignId", instanceId, "grantId", created.grantId(), "ownerUsername", OWNER,
            "targetUsername", TARGET, "version", stored.getMetadata().getVersion(),
            "originalActor", pending.actor(), "originalAt", pending.occurredAt().toString(),
            "pendingEventId", pending.id(), "pendingLeftForActualRestart", true);
    }

    private String instance(Actor owner) {
        return await(callsigns.create(owner, new ApiModels.CreateInstance(UUID.randomUUID().toString(), "TEST-M201-PROBE"))).callsignId();
    }

    private Harness harness(ReactiveExtensionClient target) {
        var operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var audit = new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var service = new CallsignService(target, audit, operations, access);
        return new Harness(service, new GrantService(target, service, operations, access, audit));
    }

    private ReactiveExtensionClient failing(Injection injection) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try {
                    Object result = method.invoke(client, args);
                    if (!(method.getName().equals("create") || method.getName().equals("update"))) { return result; }
                    boolean selected = switch (injection.stage()) {
                        case GRANT_WRITE -> args[0] instanceof CallsignGrant grant
                            && grant.getMetadata().getName().equals(injection.grantId()) && grant.getPendingAudit() != null;
                        case ACK_WRITE -> args[0] instanceof CallsignGrant grant
                            && grant.getMetadata().getName().equals(injection.grantId()) && grant.getPendingAudit() == null;
                        case AUDIT_WRITE -> args[0] instanceof DailyAudit day && day.getSpec().entries().stream()
                            .anyMatch(event -> event.objectId().equals(injection.grantId()));
                    };
                    if (!selected || injection.fired().get()) { return result; }
                    var failure = Mono.error(new IllegalStateException("M201 controlled write failure"));
                    if (injection.afterCommit()) {
                        // A real audit CAS conflict is retryable. Arm the injected failure until
                        // one write actually commits; assembling a failed write is not a commit.
                        return ((Mono<?>) result).flatMap(saved -> injection.fired().compareAndSet(false, true)
                            ? failure : Mono.just(saved));
                    }
                    return injection.fired().compareAndSet(false, true) ? failure : result;
                } catch (InvocationTargetException error) { throw error.getCause(); }
            });
    }

    private long count(String instanceId) {
        return await(client.countBy(CallsignGrant.class, ListOptions.builder()
            .andQuery(equal("spec.callsignId", instanceId)).andQuery(equal("spec.username", TARGET)).build()));
    }

    private List<AuditEvent> events(String grantId, Instant at) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(at))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(grantId)).toList()));
    }

    private void check(List<Check> checks, Instant started, String label, Supplier<Map<String, Object>> action) {
        try { checks.add(new Check(label, true, action.get(), null)); }
        catch (RuntimeException error) {
            // Do not serialize arbitrary exception messages, request headers or raw account objects.
            String failure = error instanceof AssertionFailure ? error.getMessage()
                : error instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value()
                : error.getClass().getSimpleName();
            checks.add(new Check(label, false, Map.of(), failure));
            lastReport = new Report(started, Instant.now(), false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }

    private static GrantModels.Create command() {
        return new GrantModels.Create(UUID.randomUUID().toString(), TARGET, CallsignGrant.Level.READ,
            CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE);
    }
    private static void ensure(boolean condition, String message) {
        if (!condition) { throw new AssertionFailure(message); }
    }
    private static void expectStatus(int expected, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "接口返回状态不符");
            return;
        }
        throw new AssertionFailure("预期拒绝没有发生");
    }
    private static <T> T await(Mono<T> mono) { return mono.block(WAIT); }
    private static Mono<ServerResponse> json(HttpStatus status, Object result) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(result);
    }
    private enum Action { CREATE, REVOKE }
    private enum Stage { GRANT_WRITE, AUDIT_WRITE, ACK_WRITE }
    private record Injection(String grantId, Stage stage, boolean afterCommit, AtomicBoolean fired) {
        private Injection(String grantId, Stage stage, boolean afterCommit) {
            this(grantId, stage, afterCommit, new AtomicBoolean());
        }
    }
    private record Harness(CallsignService callsigns, GrantService grants) { }
    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) { }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report) { super("Grant platform probe failed"); this.report = report; }
    }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
}
