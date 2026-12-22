package com.bi1kbu.qsl.reference;

import static com.bi1kbu.qsl.reference.M2ReferenceProbeSupport.failing;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.reference.BureauModels.Input;
import com.bi1kbu.qsl.reference.BureauModels.State;
import com.bi1kbu.qsl.reference.BureauModels.View;
import com.bi1kbu.qsl.reference.M2ReferenceProbeSupport.Injection;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Opt-in real Halo evidence. Fresh collaborators are explicitly distinct from a JVM restart. */
@Component
public class M2BureauProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final BureauService bureaus;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M2BureauProbeEndpoint(ReactiveExtensionClient client, AccessControl access, BureauService bureaus) {
        this.client = client;
        this.access = access;
        this.bureaus = bureaus;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslbureauprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> guarded(() -> verify(
                parameter(request, "admin"), parameter(request, "operator"), parameter(request, "viewer")))))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无卡片局探针结果"))
                : json(lastReport)))
            .POST("/restart-fixture", request -> administrator().flatMap(actor -> guarded(() ->
                restartFixture(nativeAdmin(parameter(request, "admin"))))))
            .GET("/restart-status/{bureauId}", request -> administrator().flatMap(actor -> guarded(() ->
                restartStatus(request.pathVariable("bureauId")))))
            .POST("/restart-resume", request -> administrator().flatMap(actor ->
                request.bodyToMono(RestartInput.class).switchIfEmpty(Mono.error(InputText.invalid("缺少重启前证据")))
                    .flatMap(input -> guarded(() -> resumeAfterRestart(actor, input)))))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "卡片局平台探针仅允许超管")));
    }

    private Mono<ServerResponse> guarded(Supplier<?> work) {
        return Mono.defer(() -> {
            if (!running.compareAndSet(false, true)) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "卡片局探针正在运行"));
            }
            return Mono.fromCallable(work::get).subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> running.set(false)).cache().flatMap(M2BureauProbeEndpoint::json)
                .onErrorResume(ProbeFailure.class, error -> ServerResponse.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(error.report));
        });
    }

    private Report verify(String adminName, String operatorName, String viewerName) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        var admin = nativeAdmin(adminName);
        var operator = await(access.actorFor(operatorName));
        var viewer = await(access.actorFor(viewerName));
        check(checks, started, "native-current-roles-and-service-permissions", () -> permissions(admin, operator, viewer));
        check(checks, started, "real-search-enabled-deleted-pending-indexes", () -> indexes(admin, operator));
        check(checks, started, "real-halo-object-version-cas", () -> versionConflict(admin));
        check(checks, started, "audit-failure-before-append-and-same-jvm-idempotent-recovery",
            () -> auditRecovery(admin, false));
        check(checks, started, "audit-failure-after-append-and-same-jvm-idempotent-recovery",
            () -> auditRecovery(admin, true));
        check(checks, started, "pending-fixture-left-for-actual-halo-restart", () -> restartFixture(admin));
        lastReport = new Report(started, Instant.now(), JVM_START, true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> permissions(Actor admin, Actor operator, Actor viewer) {
        ensure(operator.operator() && !operator.callsignAdmin(), "须提供真实纯操作员账号");
        ensure(!viewer.operator(), "须提供真实非操作员账号");
        for (Actor actor : List.of(admin, operator, viewer)) {
            var user = await(client.get(User.class, actor.username()));
            ensure(!Boolean.TRUE.equals(user.getSpec().getDisabled()), "测试角色账号须有效且未冻结");
        }
        var value = await(bureaus.create(admin, input("权限卡片局" + token(), true)));
        ensure(await(bureaus.get(operator, value.id())).canManage() == false, "操作员读取获得维护能力");
        var forgedOperator = new Actor(operator.username(), true, true, true);
        var forgedViewer = new Actor(viewer.username(), true, true, true);
        expectStatus(403, () -> await(bureaus.create(forgedOperator, input("拒绝" + token(), true))));
        expectStatus(403, () -> await(bureaus.edit(forgedOperator, value.id(), edit(value, false, value.name()))));
        expectStatus(403, () -> await(bureaus.state(forgedOperator, value.id(), new State(value.version(), true))));
        expectStatus(403, () -> await(bureaus.retryAudit(forgedOperator, value.id())));
        expectStatus(403, () -> await(bureaus.get(forgedViewer, value.id())));
        expectStatus(403, () -> await(bureaus.choices(forgedViewer, null, 1, 20)));
        var changed = await(bureaus.edit(admin, value.id(), edit(value, false, value.name())));
        ensure(!changed.enabled() && changed.updatedBy().equals(admin.username()), "原生管理员未能更新启用状态");
        return Map.of("bureauId", value.id(), "admin", admin.username(), "operator", operator.username(),
            "viewer", viewer.username(), "rolesResolvedFromHalo", true, "forgedRolesIgnored", true,
            "permissionScope", "current-native-role-service-checks");
    }

    private Map<String, Object> indexes(Actor admin, Actor operator) {
        String token = token();
        var active = await(bureaus.create(admin, input(token + "正常", true)));
        var disabled = await(bureaus.create(admin, input(token + "停用", false)));
        var removed = await(bureaus.create(admin, input(token + "删除", true)));
        removed = await(bureaus.state(admin, removed.id(), new State(removed.version(), true)));
        var pending = leavePending(admin, input(token + "待补", true), false);
        var choices = await(bureaus.choices(operator, token.toLowerCase(), 1, 100));
        ensure(choices.total() == 1 && choices.items().getFirst().id().equals(active.id()), "正式选择未排除停用/软删/待补条目");
        ensure(!choices.canManage(), "操作员分页能力错误");
        ensure(await(bureaus.list(operator, token, true, false, 1, 100)).total() == 2, "启用未删列表索引错误");
        ensure(await(bureaus.list(operator, token, false, false, 1, 100)).total() == 1, "停用列表索引错误");
        ensure(await(bureaus.list(operator, token, null, true, 1, 100)).total() == 1, "已删列表索引错误");
        ensure(countPending(token) == 1, "真实审计待补索引缺项");
        var renamed = await(bureaus.edit(admin, active.id(), edit(active, true, "更名" + token())));
        ensure(await(bureaus.choices(operator, token, 1, 100)).total() == 0, "更名后搜索索引残留旧名称");
        ensure(await(bureaus.choices(operator, renamed.name(), 1, 100)).total() == 1, "更名后新搜索索引缺项");
        await(bureaus.retryAudit(admin, pending.getMetadata().getName()));
        ensure(countPending(token) == 0, "补审计后待补索引未清理");
        ensure(await(bureaus.choices(operator, token, 1, 100)).total() == 1, "补审计后条目未成为正式可选项");
        var restored = await(bureaus.state(admin, removed.id(), new State(removed.version(), false)));
        ensure(await(bureaus.choices(operator, token, 1, 100)).total() == 2, "恢复后正式选择索引错误");
        return Map.of("queryToken", token, "activeId", renamed.id(), "disabledId", disabled.id(),
            "restoredId", restored.id(), "pendingId", pending.getMetadata().getName(),
            "initialChoiceCount", 1, "finalChoiceCount", 2, "finalPendingCount", 0);
    }

    private Map<String, Object> versionConflict(Actor admin) {
        var created = await(bureaus.create(admin, input("版本冲突" + token(), true)));
        var stale = await(client.get(Bureau.class, created.id()));
        var changed = await(bureaus.edit(admin, created.id(), edit(created, false, created.name())));
        try {
            await(client.update(stale));
            throw new AssertionFailure("真实Halo未拒绝旧版本覆盖");
        } catch (OptimisticLockingFailureException expected) {
            ensure(await(bureaus.get(admin, created.id())).equals(changed), "旧版本冲突改写当前资料");
        }
        expectStatus(409, () -> await(bureaus.state(admin, created.id(), new State(created.version(), true))));
        return Map.of("bureauId", created.id(), "staleVersion", stale.getMetadata().getVersion(),
            "currentVersion", changed.version(), "platformCasRejected", true);
    }

    private Map<String, Object> auditRecovery(Actor admin, boolean afterCommit) {
        var before = leavePending(admin, input("审计故障" + token(), true), afterCommit);
        var event = before.getPendingAudit();
        int expected = afterCommit ? 1 : 0;
        ensure(events(before).size() == expected, "故障注入前后审计提交证据错误");
        var fresh = service(client);
        var recovered = await(fresh.retryAudit(admin, before.getMetadata().getName()));
        var after = await(client.get(Bureau.class, recovered.id()));
        ensure(after.getPendingAudit() == null && after.getSpec().equals(before.getSpec()), "补记改变业务事实或未清理待补");
        ensure(events(after).stream().map(value -> value.withRecordedAt(null)).toList().equals(List.of(event.withRecordedAt(null))), "补记未保留原操作者UTC时间或重复事件");
        ensure(await(fresh.retryAudit(admin, recovered.id())).equals(recovered), "重复补记不是幂等");
        return Map.of("bureauId", recovered.id(), "originalActor", event.actor(), "occurredAt", event.occurredAt().toString(),
            "afterAuditCommit", afterCommit, "auditCountBeforeRecovery", expected, "auditCountAfterRecovery", 1,
            "recoveryScope", "fresh-collaborators-same-jvm", "actualJvmRestartVerified", false);
    }

    private Bureau leavePending(Actor admin, Input input, boolean afterCommit) {
        String id = RequestIdentity.name("bureau", admin.username(), input.requestId());
        var injection = new Injection(value -> value instanceof DailyAudit day
            && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(id)), afterCommit);
        expectStatus(503, () -> await(service(failing(client, injection)).create(admin, input)));
        ensure(injection.fired().get(), "预期日审计故障未注入");
        var value = await(client.get(Bureau.class, id));
        ensure(value.getPendingAudit() != null, "审计失败未保留持久待补事件");
        return value;
    }

    private Map<String, Object> restartFixture(Actor admin) {
        var value = leavePending(admin, input("真实重启待补" + token(), true), false);
        var event = value.getPendingAudit();
        var result = evidence(value);
        result.put("preparedJvmStart", JVM_START);
        result.put("pendingLeftForActualRestart", true);
        result.put("resumeInput", new RestartInput(value.getMetadata().getName(), JVM_START,
            event.id(), event.actor(), event.occurredAt()));
        return result;
    }

    private Map<String, Object> restartStatus(String id) {
        var value = await(client.get(Bureau.class, id));
        var result = evidence(value);
        result.put("currentJvmStart", JVM_START);
        result.put("recordPredatesCurrentJvm", value.getSpec().createdAt().toEpochMilli() < JVM_START);
        return result;
    }

    private Map<String, Object> resumeAfterRestart(Actor administrator, RestartInput input) {
        if (input.preparedJvmStart() <= 0 || input.preparedJvmStart() >= JVM_START) {
            throw InputText.invalid("须真实重启Halo后提供原preparedJvmStart");
        }
        var before = await(client.get(Bureau.class, InputText.required(input.bureauId(), "bureauId", 100)));
        ensure(before.getSpec().createdAt().toEpochMilli() < JVM_START, "当前进程内新建对象不能证明真实重启");
        var pending = before.getPendingAudit();
        if (pending == null) {
            var matching = events(before);
            ensure(matching.size() == 1, "已恢复样本没有唯一原审计事件");
            pending = matching.getFirst();
        }
        ensure(pending.id().equals(input.eventId()) && pending.actor().equals(input.originalActor())
            && pending.occurredAt().equals(input.occurredAt()), "重启前证据与持久事件不一致");
        var recovered = await(bureaus.retryAudit(administrator, input.bureauId()));
        var after = await(client.get(Bureau.class, input.bureauId()));
        ensure(!recovered.auditPending() && after.getSpec().equals(before.getSpec()), "真实重启后补记未完成或改写业务事实");
        ensure(events(after).stream().map(value -> value.withRecordedAt(null)).toList().equals(List.of(pending.withRecordedAt(null))), "真实重启后原审计身份时间或幂等性错误");
        ensure(await(bureaus.retryAudit(administrator, input.bureauId())).equals(recovered), "重复补记不是幂等");
        var result = evidence(after);
        result.put("preparedJvmStart", input.preparedJvmStart());
        result.put("currentJvmStart", JVM_START);
        result.put("originalActor", pending.actor());
        result.put("occurredAt", pending.occurredAt().toString());
        result.put("actualJvmRestartVerified", true);
        return result;
    }

    private LinkedHashMap<String, Object> evidence(Bureau value) {
        var result = new LinkedHashMap<String, Object>();
        result.put("bureauId", value.getMetadata().getName());
        result.put("version", value.getMetadata().getVersion());
        result.put("createdBy", value.getSpec().createdBy());
        result.put("createdAt", value.getSpec().createdAt().toString());
        result.put("auditPending", value.getPendingAudit() != null);
        result.put("auditCount", events(value).size());
        if (value.getPendingAudit() != null) {
            result.put("eventId", value.getPendingAudit().id());
            result.put("originalActor", value.getPendingAudit().actor());
            result.put("occurredAt", value.getPendingAudit().occurredAt().toString());
        }
        return result;
    }

    private List<AuditEvent> events(Bureau value) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(value.getSpec().createdAt()))
            .map(auditEvents -> auditEvents.stream()
                .filter(event -> event.objectId().equals(value.getMetadata().getName())).toList()));
    }

    private long countPending(String token) {
        return await(client.countBy(Bureau.class, ListOptions.builder()
            .andQuery(contains("search", ReferenceText.key(token))).andQuery(equal("auditPending", "true")).build()));
    }

    private BureauService service(ReactiveExtensionClient target) {
        var operations = new ReferenceOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        return new BureauService(target, operations, new ReferenceAudit(target, operations, new AuditWriter(target, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance()))), access);
    }

    private Actor nativeAdmin(String name) {
        var actor = await(access.actorFor(name));
        ensure(actor.callsignAdmin() && !actor.superuser(), "须提供真实非超管呼号管理员账号");
        return actor;
    }

    private static Input input(String name, boolean enabled) {
        return new Input(UUID.randomUUID().toString(), null, name, "中国", "测试收件组", "北京市", "测试中转地址",
            null, "测试范围", null, null, "M2-04真实Halo探针", null, enabled);
    }

    private static Input edit(View value, boolean enabled, String name) {
        return new Input(null, value.version(), name, value.country(), value.recipient(), value.addressLine1(), value.addressLine2(),
            value.postalCode(), value.serviceArea(), value.phone(), value.email(), value.instructions(), value.verifiedAt(), enabled);
    }

    private void check(List<Check> checks, Instant started, String label, Supplier<Map<String, Object>> work) {
        try { checks.add(new Check(label, true, work.get(), null)); }
        catch (RuntimeException error) {
            String reason = error instanceof AssertionFailure ? error.getMessage()
                : error instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value()
                : error.getClass().getSimpleName();
            checks.add(new Check(label, false, Map.of(), reason));
            lastReport = new Report(started, Instant.now(), JVM_START, false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }

    private static void expectStatus(int expected, Runnable work) {
        try { work.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "返回状态不符，应为" + expected);
            return;
        }
        throw new AssertionFailure("预期拒绝没有发生，应为" + expected);
    }

    private static String parameter(ServerRequest request, String name) {
        return InputText.required(request.queryParam(name).orElse(null), name, 100);
    }

    private static void ensure(boolean value, String reason) { if (!value) { throw new AssertionFailure(reason); } }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static String token() { return UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(java.util.Locale.ROOT); }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }

    public record RestartInput(String bureauId, long preparedJvmStart, String eventId, String originalActor, Instant occurredAt) { }
    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, long jvmStart, boolean passed, List<Check> checks) { }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report value) { super("Bureau platform probe failed"); report = value; }
    }
}
