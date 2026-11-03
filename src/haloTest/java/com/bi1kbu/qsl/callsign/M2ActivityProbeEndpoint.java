package com.bi1kbu.qsl.callsign;

import static com.bi1kbu.qsl.callsign.CallsignGrant.Level.MANAGE;
import static com.bi1kbu.qsl.callsign.CallsignGrant.Level.OPERATE;
import static com.bi1kbu.qsl.callsign.CallsignGrant.Level.READ;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.audit.DailyAudit;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardModels;
import com.bi1kbu.qsl.card.CardService;
import com.bi1kbu.qsl.card.StockModels;
import com.bi1kbu.qsl.card.StockService;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.management.ManagementFactory;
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
import tools.jackson.databind.json.JsonMapper;

/** Focused activity integration evidence, present only in the opt-in halo-test JAR. */
@Component
public class M2ActivityProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final AccessControl access;
    private final CallsignService callsigns;
    private final ActivityService activities;
    private final GrantService grants;
    private final QsoService qsos;
    private final CardService cards;
    private final StockService stock;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M2ActivityProbeEndpoint(ReactiveExtensionClient client, AccessControl access, CallsignService callsigns,
                                    ActivityService activities, GrantService grants, QsoService qsos,
                                    CardService cards, StockService stock) {
        this.client = client;
        this.access = access;
        this.callsigns = callsigns;
        this.activities = activities;
        this.grants = grants;
        this.qsos = qsos;
        this.cards = cards;
        this.stock = stock;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslactivityprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> administrator().flatMap(actor -> guarded(() ->
                verify(actor, parameter(request, "owner"), parameter(request, "operator")))))
            .GET("/result", request -> administrator().flatMap(actor -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无活动探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .POST("/restart-fixture", request -> administrator().flatMap(actor -> guarded(() ->
                restartFixture(owner(parameter(request, "owner"))))))
            .GET("/restart-status/{callsignId}/{activityId}", request -> administrator().flatMap(actor -> guarded(() ->
                restartStatus(request.pathVariable("callsignId"), request.pathVariable("activityId"),
                    preparedJvmStart(request)))))
            .build();
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "活动平台探针仅允许超管")));
    }

    private Mono<ServerResponse> guarded(Supplier<?> action) {
        return Mono.defer(() -> {
            if (!running.compareAndSet(false, true)) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "活动探针正在运行"));
            }
            return Mono.fromCallable(action::get).subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> running.set(false)).cache().flatMap(value -> json(HttpStatus.OK, value))
                .onErrorResume(ProbeFailure.class, error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
        });
    }

    private Report verify(Actor administrator, String ownerName, String operatorName) {
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        var owner = owner(ownerName);
        var operator = await(access.actorFor(operatorName));
        ensure(operator.operator() && !operator.callsignAdmin(), "须提供真实纯操作员账号");
        check(checks, started, "stable-default-and-default-delete-denial", () -> defaultActivity(owner));
        check(checks, started, "native-p02-grants-instance-isolation-and-list-indexes", () -> permissions(owner, operator));
        check(checks, started, "activity-edits-deletion-keep-qso-and-card-snapshots-and-create-replay",
            () -> snapshots(owner));
        check(checks, started, "pending-audit-original-identity-time-and-same-jvm-recovery",
            () -> auditRecovery(owner, administrator));
        check(checks, started, "pending-fixture-left-for-actual-restart", () -> restartFixture(owner));
        lastReport = new Report(started, Instant.now(), JVM_START, true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> defaultActivity(Actor owner) {
        var command = new ApiModels.CreateInstance(key(), "TESTM204");
        var instance = await(callsigns.create(owner, command));
        var repeated = await(callsigns.create(owner, command));
        ensure(instance.defaultActivity().activityId().equals(repeated.defaultActivity().activityId()), "重放创建生成不同默认活动");
        var page = await(activities.list(owner, instance.callsignId(), null, false, 1, 100));
        ensure(page.total() == 1 && page.items().getFirst().defaultActivity(), "新实例不是唯一默认活动");
        var initial = page.items().getFirst();
        var edited = await(activities.edit(owner, instance.callsignId(), initial.id(), edit(initial, initial.name(), "默认模板修改")));
        ensure(edited.defaultActivity() && edited.id().equals(initial.id()), "默认模板编辑改变活动身份");
        expectStatus(409, () -> await(activities.state(owner, instance.callsignId(), initial.id(),
            new ActivityModels.State(edited.version(), true))));
        return Map.of("callsignId", instance.callsignId(), "defaultActivityId", initial.id(),
            "defaultCount", 1, "templateEditable", true, "defaultDeleteDenied", true);
    }

    private Map<String, Object> permissions(Actor owner, Actor operator) {
        var first = instance(owner);
        var second = instance(owner);
        String token = key();
        var activity = await(activities.create(owner, first, input(token, "索引活动" + token)));
        var other = await(activities.create(owner, second, input(key(), activity.name())));
        expectStatus(403, () -> await(activities.get(operator, first, activity.id())));
        var grant = await(grants.create(owner, first, new GrantModels.Create(key(), operator.username(), READ, READ, READ)));
        await(activities.get(operator, first, activity.id()));
        expectStatus(403, () -> await(activities.create(operator, first, input(key(), "只读拒绝"))));
        grant = await(grants.edit(owner, first, grant.grantId(), new GrantModels.Edit(grant.version(), true, READ, OPERATE, READ)));
        var changed = await(activities.edit(operator, first, activity.id(), edit(activity, "改名活动" + token, "更新后可检索")));
        var operatorCreated = await(activities.create(operator, first, input(key(), "操作员新活动" + token)));
        ensure(changed.updatedBy().equals(operator.username()) && changed.createdBy().equals(owner.username()), "活动编辑身份错误");
        expectStatus(403, () -> await(activities.state(operator, first, changed.id(), new ActivityModels.State(changed.version(), true))));
        expectStatus(403, () -> await(activities.get(operator, second, other.id())));
        expectStatus(404, () -> await(activities.get(owner, first, other.id())));
        ensure(await(activities.list(operator, first, "改名活动" + token, false, 1, 100)).total() == 1, "真实搜索索引没有更新");
        ensure(await(activities.list(operator, first, "索引活动" + token, false, 1, 100)).total() == 0, "更名后旧搜索索引残留");
        grant = await(grants.edit(owner, first, grant.grantId(), new GrantModels.Edit(grant.version(), true, READ, MANAGE, READ)));
        var deleted = await(activities.state(operator, first, changed.id(), new ActivityModels.State(changed.version(), true)));
        ensure(deleted.deleted(), "P02管理无法软删除普通活动");
        ensure(await(activities.list(operator, first, token, true, 1, 100)).total() == 1, "真实软删索引未返回隐藏活动");
        ensure(await(activities.list(operator, first, "改名活动" + token, false, 1, 100)).total() == 0, "正常列表没有排除软删活动");
        ensure(await(activities.list(owner, second, token, false, 1, 100)).total() == 1, "同名不同实例的活动受到串改");
        return Map.of("firstCallsignId", first, "secondCallsignId", second, "activityId", changed.id(),
            "operatorCreatedActivityId", operatorCreated.id(), "nativeGrantId", grant.grantId(),
            "readOperateManageChecked", true, "crossInstanceRejected", true, "indexedDeletionChecked", true);
    }

    private Map<String, Object> snapshots(Actor owner) {
        String callsignId = instance(owner);
        var activity = await(activities.create(owner, callsignId, input(key(), "原活动" + key())));
        var command = qso(activity.id());
        var original = await(qsos.create(owner, callsignId, command));
        var design = await(stock.createDesign(owner, callsignId, new StockModels.CreateDesign(key(), "活动快照探针", null)));
        var batch = await(stock.createBatch(owner, callsignId, new StockModels.CreateBatch(key(), design.cardDesignId(), "探针批次", 2L, 2L)));
        var card = await(cards.create(owner, callsignId, new CardModels.CreateCard(key(), batch.batchId(), List.of(original.qsoId()))));
        var editedQso = await(qsos.edit(owner, callsignId, original.qsoId(), new ApiModels.EditQso(original.version(),
            original.qsoDate(), original.timeOn(), original.stationCallsign(), original.call(), original.mode(), original.band(),
            "14.075", original.myCity(), original.myGridsquare(), original.qth(), original.address(), original.gridsquare(),
            original.callSubject(), original.myRig(), original.myAntenna(), original.myFeedline(), original.txPwr(),
            original.rig(), original.antenna(), original.feedline(), original.rxPwr())));
        String qsoBefore = JSON.writeValueAsString(await(client.get(Qso.class, original.qsoId())));
        String cardBefore = JSON.writeValueAsString(await(client.get(Card.class, card.cardId())));
        var updated = await(activities.edit(owner, callsignId, activity.id(), edit(activity, "更名后活动", "上海新模板")));
        await(activities.state(owner, callsignId, updated.id(), new ActivityModels.State(updated.version(), true)));
        ensure(JSON.writeValueAsString(await(client.get(Qso.class, original.qsoId()))).equals(qsoBefore), "活动编辑或软删除改写了既往QSO");
        ensure(JSON.writeValueAsString(await(client.get(Card.class, card.cardId()))).equals(cardBefore), "活动编辑或软删除改写了既往卡片");
        ensure(await(qsos.create(owner, callsignId, command)).equals(editedQso), "活动软删后原创建重放未返回QSO当前值");
        expectStatus(409, () -> await(qsos.create(owner, callsignId, qso(activity.id()))));
        expectStatus(404, () -> await(qsos.create(owner, instance(owner), qso(activity.id()))));
        return Map.of("callsignId", callsignId, "activityId", activity.id(), "qsoId", original.qsoId(), "cardId", card.cardId(),
            "qsoAndCardBytesUnchangedAfterActivityChanges", true, "deletedActivityCreateReplayReturnsCurrentQso", true);
    }

    private Map<String, Object> auditRecovery(Actor owner, Actor administrator) {
        var value = leavePending(owner);
        var pending = value.getPendingAudit();
        expectStatus(409, () -> await(activities.useForQso(owner, value.getSpec().callsignId(), value.getMetadata().getName(),
            selected -> Mono.just(selected.getMetadata().getName()))));
        var restored = await(activities.retryAudit(administrator, value.getSpec().callsignId(), value.getMetadata().getName()));
        var after = await(client.get(Activity.class, restored.id()));
        ensure(after.getSpec().equals(value.getSpec()) && after.details().equals(value.details()) && after.getPendingAudit() == null,
            "活动补记改变事实或未完成");
        ensure(createEvents(after).stream().map(event -> event.withRecordedAt(null)).toList().equals(List.of(pending.withRecordedAt(null))), "活动审计未保留原身份时间或重复写入");
        ensure(await(activities.retryAudit(administrator, value.getSpec().callsignId(), restored.id())).equals(restored), "重复补记不是幂等");
        return Map.of("callsignId", restored.callsignId(), "activityId", restored.id(), "originalActor", pending.actor(),
            "occurredAt", pending.occurredAt().toString(), "createAuditCount", 1,
            "recoveryScope", "same-jvm-production-service", "actualJvmRestartVerified", false);
    }

    private Activity leavePending(Actor owner) {
        String callsignId = instance(owner);
        var input = input(key(), "重启待补活动" + key());
        String id = RequestIdentity.name("activity", callsignId + ":" + owner.username(), input.requestId());
        var fired = new AtomicBoolean();
        var brokenAudit = (ReactiveExtensionClient) Proxy.newProxyInstance(ReactiveExtensionClient.class.getClassLoader(),
            new Class<?>[] {ReactiveExtensionClient.class}, (proxy, method, args) -> {
                if ((method.getName().equals("create") || method.getName().equals("update"))
                    && args[0] instanceof DailyAudit day
                    && day.getSpec().entries().stream().anyMatch(event -> event.objectId().equals(id))
                    && fired.compareAndSet(false, true)) {
                    return Mono.error(new IllegalStateException("M204 controlled activity audit failure"));
                }
                try { return method.invoke(client, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
            });
        var operations = new CallsignOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        operations.indexesReady();
        var broken = new ActivityService(client, callsigns, operations, new AuditWriter(brokenAudit, new com.bi1kbu.qsl.audit.AuditOperations(new com.bi1kbu.qsl.backup.QslMaintenance())));
        expectStatus(503, () -> await(broken.create(owner, callsignId, input)));
        ensure(fired.get(), "活动日审计故障未注入");
        var value = await(client.get(Activity.class, id));
        ensure(value.getPendingAudit() != null && createEvents(value).isEmpty(), "活动未保留尚未追加的持久审计事件");
        return value;
    }

    private Map<String, Object> restartFixture(Actor owner) {
        var value = leavePending(owner);
        var result = evidence(value);
        result.put("preparedJvmStart", JVM_START);
        result.put("pendingLeftForActualRestart", true);
        result.put("recoveryMethod", "POST");
        result.put("recoveryPath", "/apis/console.api.qsl.halo.run/v1alpha1/instances/" + value.getSpec().callsignId()
            + "/activities/" + value.getMetadata().getName() + "/retry-audit");
        return result;
    }

    private Map<String, Object> restartStatus(String callsignId, String id, long preparedJvmStart) {
        var value = await(client.get(Activity.class, id));
        ensure(value.getSpec().callsignId().equals(callsignId), "样本所属实例不匹配");
        var entries = createEvents(value);
        ensure(entries.size() <= 1, "活动创建审计重复");
        if (value.getPendingAudit() == null) {
            ensure(entries.size() == 1 && entries.getFirst().actor().equals(value.getSpec().createdBy())
                && entries.getFirst().occurredAt().equals(value.getSpec().createdAt()), "恢复后原操作者或UTC时间错误");
        }
        var result = evidence(value);
        result.put("currentJvmStart", JVM_START);
        result.put("preparedJvmStart", preparedJvmStart);
        result.put("actualJvmRestartObserved", preparedJvmStart > 0 && preparedJvmStart < JVM_START
            && value.getSpec().createdAt().toEpochMilli() < JVM_START);
        return result;
    }

    private LinkedHashMap<String, Object> evidence(Activity value) {
        var result = new LinkedHashMap<String, Object>();
        result.put("callsignId", value.getSpec().callsignId());
        result.put("activityId", value.getMetadata().getName());
        result.put("version", value.getMetadata().getVersion());
        result.put("originalActor", value.getSpec().createdBy());
        result.put("occurredAt", value.getSpec().createdAt().toString());
        result.put("eventId", value.getMetadata().getName() + ":create");
        result.put("auditPending", value.getPendingAudit() != null);
        result.put("createAuditCount", createEvents(value).size());
        return result;
    }

    private List<AuditEvent> createEvents(Activity value) {
        return await(AuditProbeSupport.entries(client, AuditWriter.dayOf(value.getSpec().createdAt()))
            .map(auditEvents -> auditEvents.stream()
                .filter(event -> event.id().equals(value.getMetadata().getName() + ":create")).toList()));
    }

    private Actor owner(String name) {
        var actor = await(access.actorFor(name));
        ensure(actor.callsignAdmin() && !actor.superuser(), "须提供真实非超管呼号管理员账号");
        return actor;
    }

    private String instance(Actor owner) {
        return await(callsigns.create(owner, new ApiModels.CreateInstance(key(), "TESTM204"))).callsignId();
    }

    private static ActivityModels.Input input(String request, String name) {
        return new ActivityModels.Input(request, null, name, "M2-04活动探针", null, null, "/P",
            new Activity.Template(null, null, null, "10", "北京", "OM89"));
    }

    private static ActivityModels.Input edit(ActivityModels.View value, String name, String location) {
        return new ActivityModels.Input(null, value.version(), name, value.description(), value.startsAt(), value.endsAt(),
            "/MM", new Activity.Template(null, null, null, "25", location, "PM01"));
    }

    private static ApiModels.CreateQso qso(String activityId) {
        return new ApiModels.CreateQso(key(), "2026-10-21", "12:34:56", "TESTM204/P", "BG4ACT", "SSB", "20m", "14.074",
            "北京", "OM89", "上海", null, "PM01", null, null, null, null, "10", null, null, null, null, activityId);
    }

    private void check(List<Check> checks, Instant started, String label, Supplier<Map<String, Object>> action) {
        try { checks.add(new Check(label, true, action.get(), null)); }
        catch (RuntimeException error) {
            String reason = error instanceof AssertionFailure ? error.getMessage()
                : error instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value()
                : error.getClass().getSimpleName();
            checks.add(new Check(label, false, Map.of(), reason));
            lastReport = new Report(started, Instant.now(), JVM_START, false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }

    private static void expectStatus(int status, Runnable action) {
        try { action.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == status, "返回状态不符，应为" + status);
            return;
        }
        throw new AssertionFailure("预期拒绝没有发生，应为" + status);
    }

    private static long preparedJvmStart(ServerRequest request) {
        try { return Long.parseLong(request.queryParam("preparedJvmStart").orElse("0")); }
        catch (NumberFormatException error) { throw InputText.invalid("preparedJvmStart须为整数"); }
    }

    private static String parameter(ServerRequest request, String name) {
        return InputText.required(request.queryParam(name).orElse(null), name, 100);
    }

    private static String key() { return UUID.randomUUID().toString(); }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static void ensure(boolean value, String reason) { if (!value) { throw new AssertionFailure(reason); } }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }

    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(Instant startedAt, Instant finishedAt, long jvmStart, boolean passed, List<Check> checks) { }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report value) { super("Activity platform probe failed"); report = value; }
    }
}
