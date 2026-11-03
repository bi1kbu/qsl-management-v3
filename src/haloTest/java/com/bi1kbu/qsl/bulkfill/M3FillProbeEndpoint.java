package com.bi1kbu.qsl.bulkfill;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.qso.SourceIdentity;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.User;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

/** Isolated real-Extension recovery fixture, included only in the explicit halo-test artifact. */
@Component
public class M3FillProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String FILLED = "补空事实";
    private static final String MANUAL = "人工后续更正";

    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final QsoService qsos;
    private final QsoImportMutations mutations;
    private final FillService fills;
    private final AuditWriter audit;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M3FillProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                               CallsignService callsigns, QsoService qsos,
                               QsoImportMutations mutations, FillService fills, AuditWriter audit) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.mutations = mutations;
        this.fills = fills;
        this.audit = audit;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm3fillprobe.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/prepare-restart", this::prepareRequest)
            .POST("/prepare-backup", this::prepareRequest)
            .GET("/result", request -> onlyProbePort(request).then(administrator()).flatMap(ignored -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无M3补空探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<ServerResponse> prepareRequest(org.springframework.web.reactive.function.server.ServerRequest request) {
        return onlyProbePort(request).then(administrator()).flatMap(ignored -> Mono.defer(() -> {
                String owner = InputText.required(request.queryParam("owner").orElse(null), "owner", 253);
                if (!running.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "M3补空探针正在运行"));
                }
                return Mono.fromCallable(() -> prepare(owner)).subscribeOn(Schedulers.boundedElastic())
                    .doFinally(signal -> running.set(false)).cache()
                    .flatMap(report -> json(HttpStatus.OK, report))
                    .onErrorResume(ProbeFailure.class, error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
            }));
    }

    private static Mono<Void> onlyProbePort(
            org.springframework.web.reactive.function.server.ServerRequest request) {
        int port = request.uri().getPort();
        return "127.0.0.1".equals(request.uri().getHost())
            && (port == 8091 || port == 8092 || port == 8095) ? Mono.empty() : Mono.error(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在127.0.0.1:8091/8092/8095可用"));
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "M3补空探针仅允许超管执行和查看")));
    }

    private Report prepare(String ownerName) {
        String runId = UUID.randomUUID().toString();
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        try {
            Actor owner = nativeActor(ownerName);
            ensure(owner.callsignAdmin() && !owner.superuser(), "owner须为真实非超管呼号管理员");
            checks.add(new Check("native-owner-and-isolated-extension-fixture", true,
                fixture(owner, runId), null));
            lastReport = new Report(runId, started, Instant.now(), JVM_START, true, List.copyOf(checks));
            return lastReport;
        } catch (RuntimeException failure) {
            String reason = failure instanceof AssertionFailure ? failure.getMessage()
                : failure instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value()
                    : failure.getClass().getSimpleName();
            checks.add(new Check("native-owner-and-isolated-extension-fixture", false, Map.of(), reason));
            lastReport = new Report(runId, started, Instant.now(), JVM_START, false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }

    private Map<String, Object> fixture(Actor owner, String runId) {
        var instance = await(callsigns.create(owner,
            new ApiModels.CreateInstance(UUID.randomUUID().toString(),
                "M3FIL" + runId.substring(0, 8).toUpperCase())));
        String callsignId = instance.callsignId();
        String activityId = instance.defaultActivity().activityId();
        // Test-only origin: the QSO stores raw fields and effective retained values directly,
        // so recovery exercises provenance serialization without creating an attachment.
        String batchId = "m3-fill-probe-" + runId;
        String firstId = "m3-fill-first-" + UUID.randomUUID();
        String secondId = "m3-fill-second-" + UUID.randomUUID();
        var fields = QsoInput.validateHistorical(read(new LinkedHashMap<String, Object>(Map.of(
            "qsoDate", "2026-10-23", "timeOn", "09:17", "stationCallsign", "BI1KBU",
            "call", "BG1ABC", "mode", "FT8", "band", "20m", "freq", "14.074")),
            ApiModels.CreateQso.class));
        var raw = new AdifDocument.Field("APP_M3_NOTE", "原始扩展值", "S", Map.of());
        var declaration = new AdifDocument.Field("USERDEF1", "APP_M3_NOTE,S", null, Map.of());
        var definition = new AdifDocument.Definition("1", "APP_M3_NOTE", "S", null, null,
            Map.of(), declaration);
        var retained = List.of(new AdifRetainedValues.Value(raw, definition, "S"));
        var firstSource = new SourceIdentity("M3-FILL-PROBE", "APP_RECORD_ID", "first-" + runId);
        var secondSource = new SourceIdentity("M3-FILL-PROBE", "APP_RECORD_ID", "second-" + runId);
        createSourceQso(owner, callsignId, activityId, firstId, fields, batchId, 1, firstSource, raw,
            definition, retained);
        createSourceQso(owner, callsignId, activityId, secondId, fields, batchId, 2, secondSource, raw,
            definition, retained);
        verifySourceIndexes(callsignId, batchId, firstId, secondId, firstSource, secondSource,
            retained);
        Long frozenFirstVersion = await(client.get(Qso.class, firstId)).getMetadata().getVersion();
        Long frozenSecondVersion = await(client.get(Qso.class, secondId)).getMetadata().getVersion();
        var created = await(fills.create(owner, callsignId,
            new FillModels.Create(UUID.randomUUID().toString(),
                new FillTask.Scope(FillTask.ScopeKind.SELECTED, null, null, List.of(firstId, secondId)),
                Map.of("qth", FILLED), "M3补空重启探针：已核对原始台账", false)));
        ensure(created.state() == FillTask.State.DRAFT && created.total() == 2
            && created.counts().getOrDefault("READY", 0L) == 2L, "补空预览未形成两条待补项");
        String taskId = created.id();
        var task = await(client.get(FillTask.class, taskId));
        var identity = await(client.get(User.class, owner.username())).getMetadata().getCreationTimestamp();
        task.setRunner(owner.username());
        task.setRunnerIdentity(identity);
        task.setConfirmedAt(Instant.now());
        task.setSession("m3-fill-probe-old-session-" + runId);
        task.setState(FillTask.State.RUNNING);
        task = await(client.update(task));
        var result = await(client.listBy(FillItem.class,
            ListOptions.builder().andQuery(equal("taskId", taskId)).build(),
            PageRequestImpl.of(1, 10)));
        ensure(result.getTotal() == 2, "补空逐条Extension数量不正确");
        var first = result.getItems().stream().filter(item -> firstId.equals(item.getSpec().qsoId()))
            .findFirst().orElseThrow(() -> new AssertionFailure("找不到首条补空项"));
        String firstItemId = first.getMetadata().getName();
        var second = result.getItems().stream().filter(item -> secondId.equals(item.getSpec().qsoId()))
            .findFirst().orElseThrow(() -> new AssertionFailure("找不到次条补空项"));
        var injected = new AtomicBoolean(false);
        var operations = new FillOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        var interrupted = new FillService(interceptAppliedUpdate(client, injected), callsigns,
            operations, audit, access, mutations);
        interrupted.start();
        try {
            try { await(interrupted.processItem(task, owner, first)); }
            catch (ResponseStatusException expected) {
                ensure(expected.getStatusCode().value() == 503, "受控中断返回非预期状态");
            }
        } finally { interrupted.stop(); }
        ensure(injected.get(), "未在QSO已提交、逐条结果未保存时触发故障");
        first = await(client.get(FillItem.class, first.getMetadata().getName()));
        second = await(client.get(FillItem.class, second.getMetadata().getName()));
        ensure(first.getState() == FillItem.State.READY && first.getAttemptedAt() != null
            && second.getState() == FillItem.State.READY && second.getAttemptedAt() == null,
            "受控中断未保留可恢复的逐条状态");
        var filled = await(client.get(Qso.class, firstId));
        ensure(FILLED.equals(filled.getSpec().fields().qth())
            && filled.getMutationReceipts().stream().anyMatch(receipt ->
                firstItemId.equals(receipt.commandId())
                    && receipt.changedFields().contains("qth")),
            "首条QSO已补值或命令回执未持久化");
        var current = await(qsos.get(owner, callsignId, firstId));
        var edit = new LinkedHashMap<String, Object>();
        edit.put("version", current.version());
        edit.put("qsoDate", current.qsoDate());
        edit.put("timeOn", current.timeOn());
        edit.put("stationCallsign", current.stationCallsign());
        edit.put("call", current.call());
        edit.put("mode", current.mode());
        edit.put("band", current.band());
        edit.put("freq", current.freq());
        edit.put("qth", MANUAL);
        edit.put("confirmIncomplete", true);
        var edited = await(qsos.edit(owner, callsignId, firstId, read(edit, ApiModels.EditQso.class)));
        ensure(MANUAL.equals(edited.qth()) && await(client.get(FillTask.class, taskId)).getState()
            == FillTask.State.RUNNING, "重启夹具未保留RUNNING任务和人工更正");
        var fixture = new LinkedHashMap<String, Object>();
        fixture.put("callsignId", callsignId);
        fixture.put("taskId", taskId);
        fixture.put("firstQsoId", firstId);
        fixture.put("secondQsoId", secondId);
        fixture.put("firstItemId", firstItemId);
        fixture.put("secondItemId", second.getMetadata().getName());
        fixture.put("frozenFirstVersion", frozenFirstVersion);
        fixture.put("frozenSecondVersion", frozenSecondVersion);
        fixture.put("expectedSecondVersion", await(client.get(Qso.class, secondId)).getMetadata().getVersion());
        fixture.put("expectedFirstQth", MANUAL);
        fixture.put("expectedSecondQth", FILLED);
        fixture.put("expectedFirstVersion", edited.version());
        fixture.put("expectedPersistedState", "RUNNING");
        fixture.put("expectedFirstItemState", "READY");
        fixture.put("rawDataIncluded", false);
        return fixture;
    }

    private void createSourceQso(Actor owner, String callsignId, String activityId,
                                 String qsoId, com.bi1kbu.qsl.qso.QsoFields fields,
                                 String batchId, int number, SourceIdentity source,
                                 AdifDocument.Field raw, AdifDocument.Definition definition,
                                 List<AdifRetainedValues.Value> retained) {
        var origin = new ImportOrigin(batchId, number, RequestIdentity.digest("m3-fill-probe", batchId),
            "m3-fill-probe.adi", "M3-FILL-PROBE", List.of(
                new AdifDocument.Field("STATION_CALLSIGN", "BI1KBU", null, Map.of()),
                new AdifDocument.Field("CALL", "BG1ABC", null, Map.of()),
                new AdifDocument.Field("APP_RECORD_ID", source.recordId(), null, Map.of()), raw),
            List.of(definition));
        var saved = await(mutations.create(owner, callsignId, activityId, qsoId,
            "m3-fill-create:" + qsoId, fields, origin, source, retained, Instant.now()));
        ensure(qsoId.equals(saved.qsoId()) && !saved.changedFields().isEmpty(),
            "原生Extension未创建来源QSO");
    }

    private void verifySourceIndexes(String callsignId, String batchId, String firstId,
                                     String secondId, SourceIdentity first, SourceIdentity second,
                                     List<AdifRetainedValues.Value> retained) {
        for (var source : List.of(first, second)) {
            var found = await(client.listBy(Qso.class,
                ListOptions.builder().andQuery(equal("sourceKeys", source.key(callsignId))).build(),
                PageRequestImpl.of(1, 10)));
            ensure(found.getTotal() == 1, "来源记录ID索引未唯一定位通联");
        }
        var batch = await(client.listBy(Qso.class,
            ListOptions.builder().andQuery(equal("importBatchIds", batchId)).build(),
            PageRequestImpl.of(1, 10)));
        ensure(batch.getTotal() == 2, "导入批次来源索引未返回两条通联");
        var roundTrip = await(client.get(Qso.class, firstId));
        ensure(roundTrip.getImportOrigin() != null
            && roundTrip.getImportOrigin().fields().stream().anyMatch(field ->
                "APP_RECORD_ID".equals(field.name()) && first.recordId().equals(field.value()))
            && roundTrip.getSourceIdentities().contains(first)
            && roundTrip.getRetainedValues() != null
            && roundTrip.getRetainedValues().equals(retained)
            && roundTrip.getMutationReceipts().size() == 1,
            "来源、扩展值或命令回执未准确序列化回读");
        try {
            createSourceQso(nativeActor(roundTrip.getSpec().createdBy()), callsignId,
                roundTrip.getSpec().activityId(), "m3-fill-clone-" + UUID.randomUUID(),
                roundTrip.getSpec().fields(), batchId, 3, first,
                retained.getFirst().field(), retained.getFirst().definition(), retained);
            throw new AssertionFailure("同来源记录ID意外允许绑定另一通联");
        } catch (ResponseStatusException blocked) {
            ensure(blocked.getStatusCode().value() == 409, "同来源记录ID拒绝状态不正确");
        }
        ensure(await(client.get(Qso.class, secondId)).getSourceIdentities().contains(second),
            "第二条来源关联未持久保存");
    }

    private ReactiveExtensionClient interceptAppliedUpdate(ReactiveExtensionClient delegate,
                                                             AtomicBoolean injected) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class},
            (proxy, method, args) -> {
                if ("update".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof FillItem item && item.getState() == FillItem.State.APPLIED
                    && injected.compareAndSet(false, true)) {
                    return Mono.error(new IllegalStateException("M3 probe: fail before saving filled item result"));
                }
                try { return method.invoke(delegate, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
            });
    }

    private Actor nativeActor(String username) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(username, null, List.of());
        return await(access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)));
    }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static <T> T read(Map<String, Object> value, Class<T> type) {
        return JSON.readValue(JSON.writeValueAsString(value), type);
    }
    private static void ensure(boolean condition, String message) {
        if (!condition) throw new AssertionFailure(message);
    }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }

    public record Check(String label, boolean passed, Map<String, Object> evidence, String failure) { }
    public record Report(String runId, Instant startedAt, Instant finishedAt, long jvmStart,
                         boolean passed, List<Check> checks) { }
    private static final class AssertionFailure extends RuntimeException {
        private AssertionFailure(String message) { super(message); }
    }
    private static final class ProbeFailure extends RuntimeException {
        private final Report report;
        private ProbeFailure(Report report) { this.report = report; }
    }
}
