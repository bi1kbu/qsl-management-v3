package com.bi1kbu.qsl.callsign;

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
import run.halo.app.extension.ReactiveExtensionClient;

/** Real Extension failure checks; this endpoint is only included in the explicit halo-test JAR. */
@Component
public class M2GovernanceProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final String OWNER = "m701-probe-owner";
    private static final String TARGET = "m701-probe-target";
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final CallsignService callsigns;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M2GovernanceProbeEndpoint(ReactiveExtensionClient client, AccessControl access, CallsignService callsigns) {
        this.client = client;
        this.access = access;
        this.callsigns = callsigns;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslgovernanceprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(administrator -> {
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "治理探针正在运行"));
                }
                return Mono.fromCallable(() -> verify(administrator)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
            }))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无治理探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "治理探针仅允许超管")));
    }

    private Report verify(Actor administrator) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        Actor owner = await(access.actorFor(OWNER));
        Actor target = await(access.actorFor(TARGET));
        check(checks, started, "fixture-accounts-current-native-roles", () -> {
            ensure(owner.callsignAdmin() && target.callsignAdmin(), "测试账号角色不符合探针前提");
            return Map.of("ownerUsername", OWNER, "targetUsername", TARGET,
                "ownerCanCreate", true, "targetEligible", true);
        });
        check(checks, started, "owner-identity-grant-generations-and-history", () -> identity(owner, target, administrator));
        for (Stage stage : Stage.values()) {
            for (boolean afterCommit : new boolean[] {false, true}) {
                check(checks, started, "change-owner-" + stage.name().toLowerCase()
                    + (afterCommit ? "-after-commit" : "-before-write"),
                    () -> failure(owner, target, administrator, stage, afterCommit));
            }
        }
        for (Stage stage : List.of(Stage.AUDIT_WRITE, Stage.ACK_WRITE)) {
            for (boolean afterCommit : new boolean[] {false, true}) {
                check(checks, started, "block-" + stage.name().toLowerCase()
                    + (afterCommit ? "-after-commit" : "-before-write"),
                    () -> blockFailure(owner, administrator, stage, afterCommit));
            }
        }
        check(checks, started, "owner-pending-audit-left-for-actual-restart", () -> pendingRestart(owner, target, administrator));
        lastReport = new Report(started, Instant.now(), true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> identity(Actor owner, Actor target, Actor administrator) {
        String id = instance(owner);
        var baseline = harness(client);
        var before = await(client.get(CallsignInstance.class, id));
        var originalHistory = events(id, before.getSpec().createdAt());
        var grant = await(baseline.grants().create(owner, id, command(TARGET)));
        ensure(grant.effective(), "接续前共享未生效");
        await(baseline.callsigns().requireOperation(target, id, PermissionNode.P03));
        var change = change(before, TARGET);
        var after = await(baseline.governance().changeOwner(administrator, id, change));
        ensure(after.ownerUsername().equals(TARGET) && !after.auditPending(), "接续未完成");
        var current = await(client.get(CallsignInstance.class, id));
        ensure(current.getSpec().grantGeneration() == before.getSpec().grantGeneration() + 1, "接续未推进授权代际");
        historicalFacts(before, current);
        ensure(events(id, before.getSpec().createdAt()).containsAll(originalHistory), "接续覆盖既有审计");
        expectStatus(403, () -> await(baseline.callsigns().requireAccessible(owner, id)));
        await(baseline.callsigns().requireGrantManager(target, id));
        await(baseline.callsigns().requireAuditAccess(target, id));
        expectStatus(409, () -> await(baseline.governance().changeOwner(administrator, id, change)));
        try {
            await(client.update(before));
            throw new AssertionFailure("Halo允许旧实例版本覆盖接续事实");
        } catch (OptimisticLockingFailureException expected) {
            ensure(await(client.get(CallsignInstance.class, id)).getSpec().ownerUsername().equals(TARGET),
                "旧版本冲突改变当前所有者");
        }
        var noOp = await(baseline.governance().changeOwner(administrator, id, change(current, TARGET)));
        ensure(noOp.version().equals(after.version()), "同身份接续不是无写入重放");
        // Return ownership to A. B's original shared grant still exists but belongs to generation zero.
        await(baseline.governance().changeOwner(administrator, id, change(current, OWNER)));
        expectStatus(403, () -> await(baseline.callsigns().requireAccessible(target, id)));
        var retained = await(client.get(CallsignGrant.class, grant.grantId()));
        var finalInstance = await(client.get(CallsignInstance.class, id));
        ensure(retained.getSpec().active()
            && retained.getSpec().grantGeneration() < finalInstance.getSpec().grantGeneration(), "旧共享历史未保留或仍属当前代际");
        ensure(!await(baseline.grants().list(owner, id, 1, 20)).items().getFirst().effective(), "旧代际共享展示仍有效");
        var regranted = await(baseline.grants().edit(owner, id, retained.getMetadata().getName(),
            new GrantModels.Edit(retained.getMetadata().getVersion(), true, CallsignGrant.Level.READ,
                CallsignGrant.Level.READ, CallsignGrant.Level.OPERATE)));
        ensure(regranted.effective(), "接续后显式重授未生效");
        ensure(await(client.get(CallsignGrant.class, regranted.grantId())).getSpec().grantGeneration()
            == finalInstance.getSpec().grantGeneration(), "显式重授未绑定当前代际");
        await(baseline.callsigns().requireOperation(target, id, PermissionNode.P03));
        historicalFacts(before, finalInstance);
        return Map.of("callsignId", id, "oldOwnerImmediatelyDenied", true, "newOwnerAuditAndGrantAccess", true,
            "oldSharedGrantRetainedButIneffective", true, "explicitRegrantWorks", true,
            "generation", finalInstance.getSpec().grantGeneration(), "historicalFactsPreserved", true);
    }

    private Map<String, Object> failure(Actor owner, Actor target, Actor administrator,
                                        Stage stage, boolean afterCommit) {
        String id = instance(owner);
        var before = await(client.get(CallsignInstance.class, id));
        var injection = new Injection(id, stage, afterCommit);
        var broken = harness(failing(injection));
        expectStatus(503, () -> await(broken.governance().changeOwner(administrator, id, change(before, TARGET))));
        ensure(injection.fired().get(), "预定故障没有注入");
        var stored = await(client.get(CallsignInstance.class, id));
        boolean committed = stage != Stage.INSTANCE_WRITE || afterCommit;
        boolean acknowledged = stage == Stage.ACK_WRITE && afterCommit;
        ensure(stored.getSpec().ownerUsername().equals(committed ? TARGET : OWNER), "实际所有者与提交结果不符");
        ensure(stored.getSpec().grantGeneration() == before.getSpec().grantGeneration() + (committed ? 1 : 0), "实际授权代际错误");
        ensure((stored.getPendingAudit() != null) == (committed && !acknowledged), "审计待补状态不符");
        historicalFacts(before, stored);
        if (committed) {
            expectStatus(403, () -> await(broken.callsigns().requireAccessible(owner, id)));
            await(broken.callsigns().requireGrantManager(target, id));
        } else {
            await(broken.callsigns().requireGrantManager(owner, id));
            expectStatus(403, () -> await(broken.callsigns().requireAccessible(target, id)));
        }
        if (stage != Stage.AUDIT_WRITE) {
            expectStatus(503, () -> await(broken.governance().list(administrator)));
            expectStatus(503, () -> await(broken.governance().retryAudit(administrator, id)));
        }
        AuditEvent pending = stored.getPendingAudit();
        Instant originalAt = committed ? stored.getSpec().updatedAt() : null;
        var recovered = harness(client);
        var result = committed ? await(recovered.governance().retryAudit(administrator, id))
            : await(recovered.governance().changeOwner(administrator, id, change(before, TARGET)));
        ensure(!result.auditPending() && result.ownerUsername().equals(TARGET), "恢复后所有者或审计状态错误");
        var current = await(client.get(CallsignInstance.class, id));
        var matching = events(id, current.getSpec().updatedAt()).stream()
            .filter(event -> event.action().equals("CHANGE_OWNER")).toList();
        ensure(matching.size() == 1, "接续日审计缺失或重复");
        var event = matching.getFirst();
        ensure(event.actor().equals(administrator.username()), "接续审计丢失原操作者");
        if (committed) {
            ensure(event.occurredAt().equals(originalAt), "补记覆盖原时间");
            if (pending != null) { ensure(event.withRecordedAt(null).equals(pending.withRecordedAt(null)), "补记改变原事件"); }
        }
        historicalFacts(before, current);
        expectStatus(409, () -> await(recovered.governance().changeOwner(administrator, id, change(before, TARGET))));
        ensure(current.getSpec().grantGeneration() == before.getSpec().grantGeneration() + 1, "重试重复接续");
        return Map.of("callsignId", id, "mutationCommitted", committed, "targetActionEvents", 1,
            "permissionsImmediatelyFollowCommittedOwner", true, "originalActorAndTimePreserved", true,
            "freshQueueModelsIndexRebuild", stage != Stage.AUDIT_WRITE);
    }

    private Map<String, Object> blockFailure(Actor owner, Actor administrator, Stage stage, boolean afterCommit) {
        String id = instance(owner);
        var before = await(client.get(CallsignInstance.class, id));
        var injection = new Injection(id, stage, afterCommit);
        var broken = harness(failing(injection));
        expectStatus(503, () -> await(broken.governance().setBlocked(administrator, id,
            new GovernanceModels.BlockChange(before.getMetadata().getVersion(), true))));
        ensure(injection.fired().get(), "封锁预定故障没有注入");
        var stored = await(client.get(CallsignInstance.class, id));
        ensure(stored.getSpec().blocked(), "审计失败撤销了已提交封锁");
        ensure((stored.getPendingAudit() == null) == (stage == Stage.ACK_WRITE && afterCommit), "封锁待补状态不符");
        ensure(stored.getSpec().ownerUsername().equals(before.getSpec().ownerUsername())
            && stored.getSpec().ownerAccountCreatedAt().equals(before.getSpec().ownerAccountCreatedAt())
            && stored.getSpec().grantGeneration() == before.getSpec().grantGeneration(), "封锁修改所有者或授权代际");
        expectStatus(403, () -> await(broken.callsigns().requireAccessible(owner, id)));
        await(broken.callsigns().requireAccessible(administrator, id));
        expectStatus(403, () -> await(broken.callsigns().requireOperation(administrator, id, PermissionNode.P03)));
        var originalAt = stored.getSpec().updatedAt();
        var pending = stored.getPendingAudit();
        var recovered = harness(client);
        var finished = await(recovered.governance().retryAudit(administrator, id));
        ensure(finished.blocked() && !finished.auditPending(), "封锁补记改变封锁状态");
        var matching = events(id, originalAt).stream().filter(event -> event.action().equals("BLOCK")).toList();
        ensure(matching.size() == 1, "封锁审计缺失或重复");
        var event = matching.getFirst();
        ensure(event.actor().equals(administrator.username()) && event.occurredAt().equals(originalAt), "封锁补记覆盖原主体或时间");
        if (pending != null) { ensure(event.withRecordedAt(null).equals(pending.withRecordedAt(null)), "封锁补记改变原事件"); }
        var unblocked = await(recovered.governance().setBlocked(administrator, id,
            new GovernanceModels.BlockChange(finished.version(), false)));
        ensure(!unblocked.blocked(), "手动解封未生效");
        await(recovered.callsigns().requireOperation(owner, id, PermissionNode.P03));
        historicalFacts(before, await(client.get(CallsignInstance.class, id)));
        return Map.of("callsignId", id, "blockSurvivesAuditFailure", true, "superuserBusinessWriteDenied", true,
            "targetActionEvents", 1, "originalActorAndTimePreserved", true, "explicitUnblockRestoresOwner", true);
    }

    private Map<String, Object> pendingRestart(Actor owner, Actor target, Actor administrator) {
        String id = instance(owner);
        var before = await(client.get(CallsignInstance.class, id));
        var injection = new Injection(id, Stage.AUDIT_WRITE, false);
        expectStatus(503, () -> await(harness(failing(injection)).governance()
            .changeOwner(administrator, id, change(before, TARGET))));
        var stored = await(client.get(CallsignInstance.class, id));
        ensure(stored.getSpec().ownerUsername().equals(TARGET) && stored.getPendingAudit() != null,
            "重启样本未保留已接续待补状态");
        expectStatus(403, () -> await(callsigns.requireAccessible(owner, id)));
        await(callsigns.requireGrantManager(target, id));
        var pending = stored.getPendingAudit();
        ensure(events(id, pending.occurredAt()).stream().noneMatch(event -> event.action().equals("CHANGE_OWNER")),
            "重启样本接续审计已经补记");
        return Map.of("callsignId", id, "ownerUsername", TARGET, "previousOwnerUsername", OWNER,
            "version", stored.getMetadata().getVersion(), "generation", stored.getSpec().grantGeneration(),
            "originalActor", pending.actor(), "originalAt", pending.occurredAt().toString(),
            "pendingEventId", pending.id(), "pendingLeftForActualRestart", true);
    }

    private static void historicalFacts(CallsignInstance before, CallsignInstance after) {
        ensure(before.getMetadata().getName().equals(after.getMetadata().getName()), "实例ID被接续修改");
        var first = before.getSpec();
        var second = after.getSpec();
        ensure(first.callsign().equals(second.callsign()) && first.defaultActivityId().equals(second.defaultActivityId())
            && first.ready() == second.ready() && first.blocked() == second.blocked()
            && first.createdBy().equals(second.createdBy()) && first.createdAt().equals(second.createdAt()), "实例历史事实被接续修改");
        ensure(java.util.Objects.equals(before.getCreationDigest(), after.getCreationDigest())
            && java.util.Objects.equals(before.getProfile(), after.getProfile()), "原请求或资料被接续改写");
    }

    private GovernanceModels.OwnerChange change(CallsignInstance instance, String username) {
        var target = await(client.get(run.halo.app.core.extension.User.class, username));
        return new GovernanceModels.OwnerChange(instance.getMetadata().getVersion(), username,
            target.getMetadata().getCreationTimestamp());
    }

    private String instance(Actor owner) {
        return await(callsigns.create(owner, new ApiModels.CreateInstance(UUID.randomUUID().toString(), "TEST-M202-PROBE"))).callsignId();
    }

    private Harness harness(ReactiveExtensionClient target) {
        var operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var audit = new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        var service = new CallsignService(target, audit, operations, access);
        return new Harness(service, new GrantService(target, service, operations, access, audit),
            new CallsignGovernanceService(target, operations, access, audit));
    }

    private ReactiveExtensionClient failing(Injection injection) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                try {
                    Object result = method.invoke(client, args);
                    if (!(method.getName().equals("create") || method.getName().equals("update"))) { return result; }
                    boolean selected = switch (injection.stage()) {
                        case INSTANCE_WRITE -> args[0] instanceof CallsignInstance instance
                            && instance.getMetadata().getName().equals(injection.callsignId()) && instance.getPendingAudit() != null;
                        case ACK_WRITE -> args[0] instanceof CallsignInstance instance
                            && instance.getMetadata().getName().equals(injection.callsignId()) && instance.getPendingAudit() == null;
                        case AUDIT_WRITE -> args[0] instanceof DailyAudit day && day.getSpec().entries().stream()
                            .anyMatch(event -> event.objectId().equals(injection.callsignId()));
                    };
                    if (!selected || injection.fired().get()) { return result; }
                    var failure = Mono.error(new IllegalStateException("M202 controlled write failure"));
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

    private List<AuditEvent> events(String id, Instant at) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(at))
            .map(auditEvents -> auditEvents.stream().filter(event -> event.objectId().equals(id)).toList()));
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

    private static GrantModels.Create command(String username) {
        return new GrantModels.Create(UUID.randomUUID().toString(), username, CallsignGrant.Level.READ,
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
    private enum Stage { INSTANCE_WRITE, AUDIT_WRITE, ACK_WRITE }
    private record Injection(String callsignId, Stage stage, boolean afterCommit, AtomicBoolean fired) {
        private Injection(String callsignId, Stage stage, boolean afterCommit) {
            this(callsignId, stage, afterCommit, new AtomicBoolean());
        }
    }
    private record Harness(CallsignService callsigns, GrantService grants, CallsignGovernanceService governance) { }
    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, boolean passed, List<Check> checks) { }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report) { super("Governance platform probe failed"); this.report = report; }
    }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
}
