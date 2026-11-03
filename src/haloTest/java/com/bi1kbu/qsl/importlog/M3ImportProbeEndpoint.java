package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.audit.AuditProbeSupport;
import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.ImportOrigin;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

/** Real Extension and native attachment checks, included only in the explicit halo-test artifact. */
@Component
public class M3ImportProbeEndpoint implements CustomEndpoint {
    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final long JVM_START = ManagementFactory.getRuntimeMXBean().getStartTime();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] SOURCE = ("M3 import probe\n<ADIF_VER:5>3.1.8<EOH>"
        + "<STATION_CALLSIGN:6>BI1KBU<CALL:6>BG1ABC<QSO_DATE:8:D>20261023"
        + "<TIME_ON:4:T>0917<MODE:3:E>FT8<BAND:3:E>20M<FREQ:6:N>14.074<EOR>")
        .getBytes(StandardCharsets.US_ASCII);

    private final AccessControl access;
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final ActivityService activities;
    private final QsoService qsos;
    private final ImportOriginals originals;
    private final AuditWriter audit;
    private final QsoImportMutations mutations;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Report lastReport;

    public M3ImportProbeEndpoint(AccessControl access, ReactiveExtensionClient client,
                                 CallsignService callsigns, ActivityService activities,
                                 QsoService qsos, ImportOriginals originals, AuditWriter audit, QsoImportMutations mutations) {
        this.access = access;
        this.client = client;
        this.callsigns = callsigns;
        this.activities = activities;
        this.qsos = qsos;
        this.originals = originals;
        this.audit = audit;
        this.mutations = mutations;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qslm3importprobe.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<org.springframework.web.reactive.function.server.ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/verify", request -> runProbe(request, false, false))
            .POST("/prepare-restart", request -> runProbe(request, true, false))
            .POST("/prepare-backup", request -> runProbe(request, true, true))
            .GET("/result", request -> onlyProbePort(request).then(administrator()).flatMap(ignored -> lastReport == null
                ? Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本进程尚无M3导入探针结果"))
                : json(HttpStatus.OK, lastReport)))
            .build();
    }

    private Mono<org.springframework.web.reactive.function.server.ServerResponse> runProbe(
        org.springframework.web.reactive.function.server.ServerRequest request, boolean prepareRestart, boolean prepareBackup) {
        return onlyProbePort(request).then(administrator()).flatMap(ignored -> Mono.defer(() -> {
            String ownerName = parameter(request, "owner");
            String operatorName = parameter(request, "operator");
            if (!running.compareAndSet(false, true)) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT, "M3导入探针正在运行"));
            }
            return Mono.fromCallable(() -> verify(ownerName, operatorName, prepareRestart, prepareBackup))
                .subscribeOn(Schedulers.boundedElastic())
                .doFinally(signal -> running.set(false)).cache()
                .flatMap(report -> json(HttpStatus.OK, report))
                .onErrorResume(ProbeFailure.class, error -> json(HttpStatus.INTERNAL_SERVER_ERROR, error.report));
        }));
    }

    private Mono<Actor> administrator() {
        return access.currentActor().flatMap(actor -> actor.superuser() ? Mono.just(actor)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "M3导入探针仅允许超管执行和查看")));
    }

    private Report verify(String ownerName, String operatorName, boolean prepareRestart, boolean prepareBackup) {
        String runId = UUID.randomUUID().toString();
        Instant started = Instant.now();
        var checks = new ArrayList<Check>();
        Actor owner = nativeActor(ownerName);
        Actor operator = nativeActor(operatorName);
        ensure(owner.callsignAdmin() && !owner.superuser(), "owner须为真实非超管呼号管理员");
        ensure(operator.operator() && !operator.callsignAdmin() && !operator.superuser(),
            "operator须为真实纯操作员账号");
        String label = prepareRestart ? "prepare-real-restart-with-committed-qso-and-pending-entry"
            : "native-local-original-mapping-and-manual-recovery-roundtrip";
        check(checks, runId, started, label,
            () -> importAndRecover(owner, operator, runId, prepareRestart, prepareBackup));
        if (prepareBackup) {
            check(checks, runId, started, "pending-and-committed-merge-decisions",
                () -> prepareMergeDecisions(owner, runId));
        }
        lastReport = new Report(runId, started, Instant.now(), JVM_START, true, List.copyOf(checks));
        return lastReport;
    }

    private Map<String, Object> importAndRecover(Actor owner, Actor operator, String runId,
                                                 boolean prepareRestart, boolean prepareBackup) {
        byte[] source = prepareBackup ? backupSource() : SOURCE;
        String callsignId = await(callsigns.create(owner,
            new ApiModels.CreateInstance(key(), "M3IMP" + runId.substring(0, 8).toUpperCase()))).callsignId();
        String batchId;
        ImportBatch originalBatch;
        ImportEntry entry;
        Qso originalQso;
        boolean publicPermalink;
        var injected = new AtomicBoolean(false);
        var failUpdateOnce = new AtomicInteger(1);
        var interceptedClient = interceptEntryResultUpdate(client, failUpdateOnce, injected);
        var interruptedOps = new ImportOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        var interruptedService = service(interceptedClient, interruptedOps);
        interruptedService.start();
        try {
            var upload = await(interruptedService.upload(owner, callsignId, filePart("m3-import-probe.adi", source),
                AdifParser.Format.ADI));
            batchId = upload.id();
            originalBatch = await(client.get(ImportBatch.class, batchId));
            var preview = await(interruptedService.preview(owner, callsignId, batchId,
                AdifParser.Format.ADI, 1, 10));
            ensure(preview.total() == (prepareBackup ? 2 : 1) && preview.invalid() == 0 && preview.missingIdentity() == 0,
                "有效样本未得到一条可执行预览");
            ensure(preview.items().getFirst().mapping().fields().get("stationCallsign").equals("BI1KBU")
                && preview.items().getFirst().mapping().fields().get("call").equals("BG1ABC"),
                "QSO字段映射不正确");
            expectStatus(403, () -> await(interruptedService.get(operator, callsignId, batchId)));
            var info = await(originals.info(originalBatch.getSpec().attachmentName()));
            publicPermalink = info.permalink() != null;
            byte[] readBack = await(originals.read(originalBatch.getSpec().attachmentName()));
            ensure(info.attachmentExists() && info.fileExists()
                && ImportFiles.sha256(source).equals(ImportFiles.sha256(readBack)),
                "原生本地附件缺失或原始字节哈希不一致");
            await(interruptedService.confirm(owner, callsignId, batchId,
                new ImportModels.Confirm(upload.version(), AdifParser.Format.ADI, null, "M3 probe", false)));
            awaitSyntheticPause(interruptedService, owner, callsignId, batchId);
            ensure(injected.get(), "未在QSO已写入、逐条结果尚未保存时触发一次受控中断");
        } finally {
            interruptedService.stop();
        }

        originalBatch = await(client.get(ImportBatch.class, batchId));
        ensure(originalBatch.getPrepared() && originalBatch.getState() == ImportBatch.State.RUNNING,
            "中断前批次未持久保留已准备状态");
        entry = numberedEntry(batchId, 1);
        ensure(entry.getState() == ImportEntry.State.READY && entry.getAttemptedAt() != null,
            "注入失败未留下可安全续行的逐条状态");
        ensure(entry.getSpec().mapping().fields().call().equals("BG1ABC")
            && entry.getSpec().mapping().fields().stationCallsign().equals("BI1KBU")
            && entry.getSpec().mapping().sourceFields().stream().anyMatch(field ->
                field.name().equals("CALL") && field.value().equals("BG1ABC")),
            "Extension未准确回读映射字段及来源字段");
        String qsoId = ImportFiles.name("qso-import", batchId + ":" + entry.getSpec().number());
        originalQso = await(client.get(Qso.class, qsoId));
        ensure(originalQso.getPendingAudit() == null && originalQso.getImportOrigin() != null,
            "QSO或来源待补审计未持久保存");
        verifyAudit(originalBatch, originalQso);
        ensure(ImportFiles.sha256(source).equals(originalBatch.getSpec().sha256()),
            "持久批次SHA-256与原始导入字节不符");

        // Edit the committed QSO before retry; idempotent recovery must return this current value.
        var importedView = await(qsos.get(owner, callsignId, qsoId));
        var edit = new LinkedHashMap<String, Object>();
        edit.put("version", importedView.version());
        edit.put("qsoDate", importedView.qsoDate());
        edit.put("timeOn", importedView.timeOn());
        edit.put("stationCallsign", importedView.stationCallsign());
        edit.put("call", importedView.call());
        edit.put("mode", importedView.mode());
        edit.put("band", importedView.band());
        edit.put("freq", importedView.freq());
        edit.put("qth", "人工更正后保留");
        edit.put("confirmIncomplete", true);
        var edited = await(qsos.edit(owner, callsignId, qsoId, read(edit, ApiModels.EditQso.class)));

        if (prepareRestart) {
            var persistedBatch = await(client.get(ImportBatch.class, batchId));
            ensure(persistedBatch.getState() == ImportBatch.State.RUNNING
                && numberedEntry(batchId, 1).getState() == ImportEntry.State.READY
                && "人工更正后保留".equals(await(qsos.get(owner, callsignId, qsoId)).qth()),
                "重启夹具未保留RUNNING批次、待续逐条状态及人工更正");
            var evidence = new LinkedHashMap<String, Object>();
            evidence.put("callsignId", callsignId);
            evidence.put("batchId", batchId);
            evidence.put("qsoId", qsoId);
            evidence.put("entryId", entry.getMetadata().getName());
            evidence.put("frozenQsoVersion", originalQso.getMetadata().getVersion());
            evidence.put("expectedQsoVersion", edited.version());
            evidence.put("expectedQsoQth", "人工更正后保留");
            evidence.put("expectedPersistedState", "RUNNING");
            evidence.put("expectedEntryState", "READY");
            evidence.put("manualContinuationRequired", true);
            evidence.put("rawDataIncluded", false);
            evidence.put("attachmentLinkIncluded", false);
            if (prepareBackup) {
                var pending = numberedEntry(batchId, 2);
                String pendingQsoId = ImportFiles.name("qso-import", batchId + ":2");
                ensure(pending.getState() == ImportEntry.State.READY && pending.getAttemptedAt() == null
                    && !await(client.fetch(Qso.class, pendingQsoId).hasElement()),
                    "第二条导入项必须完全未执行");
                evidence.put("pendingEntryId", pending.getMetadata().getName());
                evidence.put("pendingQsoId", pendingQsoId);
                evidence.put("expectedEntries", 2);
            }
            return evidence;
        }

        var resumedOps = new ImportOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
        var resumedService = service(client, resumedOps);
        resumedService.start();
        try {
            var restartView = await(resumedService.get(owner, callsignId, batchId));
            ensure("PAUSED".equals(restartView.state()), "新服务实例启动时应等待人工继续");
            ensure(ImportEntry.State.READY == onlyEntry(batchId).getState()
                && "人工更正后保留".equals(await(qsos.get(owner, callsignId, qsoId)).qth()),
                "人工继续前自动处理了旧任务或覆盖了QSO更正");
            await(resumedService.resume(owner, callsignId, batchId, originalBatch.getMetadata().getVersion()));
            awaitBatchState(batchId, ImportBatch.State.COMPLETED);
        } finally {
            resumedService.stop();
        }

        var completedEntry = onlyEntry(batchId);
        var completedQso = await(client.get(Qso.class, qsoId));
        ensure(completedEntry.getState() == ImportEntry.State.IMPORTED
            && qsoId.equals(completedEntry.getQsoId()), "人工继续未完成逐条结果");
        ensure("人工更正后保留".equals(completedQso.getSpec().fields().qth())
            && completedQso.getImportOrigin().equals(originalQso.getImportOrigin()),
            "安全重试覆盖QSO人工更正或来源快照");
        verifyAudit(originalBatch, completedQso);
        return Map.of("persistentBatchEntries", 1, "sourceBytesHashVerified", true,
            "publicPermalinkPresent", publicPermalink,
            "p02UnauthorisedReadRejected", true, "injectedFailureAfterQsoCommit", true,
            "manualResumeRequiredAfterNewService", true, "importedEntryCount", 1,
            "editedQsoPreservedAcrossRetry", true, "importOriginRoundTrip", true,
            "auditCreateEvents", 1);
    }

    private Map<String, Object> prepareMergeDecisions(Actor owner, String runId) {
        String callsignId = await(callsigns.create(owner,
            new ApiModels.CreateInstance(key(), "M7MER" + runId.substring(0, 8).toUpperCase()))).callsignId();
        var targets = new ArrayList<String>();
        var source = new StringBuilder("M7 backup merge probe\n<ADIF_VER:5>3.1.8<EOH>");
        for (int number = 1; number <= 3; number++) {
            String call = "BG1AB" + (char) ('C' + number - 1);
            var input = new LinkedHashMap<String, Object>();
            input.put("requestId", key());
            input.put("qsoDate", "2026-10-23");
            input.put("timeOn", "09:1" + number);
            input.put("stationCallsign", "BI1KBU");
            input.put("call", call);
            input.put("mode", "FT8");
            input.put("band", "20m");
            input.put("freq", "14.074");
            input.put("myCity", "北京");
            input.put("gridsquare", "OM89");
            if (number == 2) input.put("qth", "ORIGINAL");
            targets.add(await(qsos.create(owner, callsignId, read(input, ApiModels.CreateQso.class))).qsoId());
            source.append("<STATION_CALLSIGN:6>BI1KBU<CALL:6>").append(call)
                .append("<QSO_DATE:8:D>20261023<TIME_ON:4:T>091").append(number)
                .append("<MODE:3:E>FT8<BAND:3:E>20M<FREQ:6:N>14.074<QTH:6>MERGED<EOR>");
        }
        String batchId;
        var normal = service(client, new ImportOperations(new com.bi1kbu.qsl.backup.QslMaintenance()));
        normal.start();
        try {
            var uploaded = await(normal.upload(owner, callsignId,
                filePart("m7-backup-merges.adi", source.toString().getBytes(StandardCharsets.US_ASCII)),
                AdifParser.Format.ADI));
            batchId = uploaded.id();
            await(normal.confirm(owner, callsignId, batchId,
                new ImportModels.Confirm(uploaded.version(), AdifParser.Format.ADI, null,
                    "M7备份MERGE断点", false)));
            awaitBatchState(batchId, ImportBatch.State.COMPLETED);
        } finally { normal.stop(); }
        var samples = new ArrayList<Map<String, Object>>();
        for (int number = 1; number <= 3; number++) {
            var entry = numberedEntry(batchId, number);
            ensure(entry.getState() == ImportEntry.State.REVIEW && entry.getDecision() == null,
                "MERGE夹具未通过正常导入形成REVIEW条目");
            String targetId = targets.get(number - 1);
            var before = await(qsos.get(owner, callsignId, targetId));
            String beforeRevision = await(client.get(Qso.class, targetId)).getBusinessRevision();
            boolean committed = number == 3;
            var injected = new AtomicBoolean();
            var savedDecision = new AtomicBoolean();
            var proxyClient = interceptMergeDecision(client, targetId, committed, savedDecision, injected);
            var operations = new ImportOperations(new com.bi1kbu.qsl.backup.QslMaintenance());
            var reviews = new ImportReviewService(proxyClient, callsigns, access, qsos, mutations,
                new ImportSources(proxyClient), operations, audit);
            operations.start();
            try {
                expectStatus(503, () -> await(reviews.resolve(owner, callsignId, batchId,
                    entry.getSpec().number(), new ImportReviewModels.Resolve(entry.getMetadata().getVersion(),
                        ImportReviewModels.Action.MERGE, targetId, before.version(), entry.getSpec().number() == 2 ? Map.of("qth",
                            com.bi1kbu.qsl.qso.QsoFieldMerge.Choice.INCOMING) : Map.of(), Map.of(), false))));
            } finally { operations.stop(); }
            var pending = numberedEntry(batchId, number);
            var target = await(client.get(Qso.class, targetId));
            ensure(injected.get() && pending.decisionPending()
                && pending.getDecision().targetRevision().equals(beforeRevision),
                "MERGE断点未保存冻结Decision");
            String commandId = pending.getDecision().commandId();
            ensure(target.getMutationReceipts().stream().anyMatch(receipt -> commandId.equals(receipt.commandId()))
                == committed, "MERGE断点提交事实与命令回执不符");
            if (number != 1) {
                editQth(owner, callsignId, targetId, "MERGE断点后人工更正");
            }
            var current = await(qsos.get(owner, callsignId, targetId));
            var evidence = new LinkedHashMap<String, Object>();
            evidence.put("scenario", number == 1 ? "uncommitted-unchanged"
                : number == 2 ? "uncommitted-stale" : "committed-with-later-edit");
            evidence.put("number", number);
            evidence.put("entryId", pending.getMetadata().getName());
            evidence.put("entryVersion", pending.getMetadata().getVersion());
            evidence.put("targetId", targetId);
            evidence.put("commandId", commandId);
            evidence.put("frozenTargetVersion", before.version());
            evidence.put("frozenTargetRevision", pending.getDecision().targetRevision());
            evidence.put("currentTargetRevision", await(client.get(Qso.class, targetId)).getBusinessRevision());
            evidence.put("currentTargetVersion", current.version());
            evidence.put("expectedQthAfterResume", number == 1 ? "MERGED" : current.qth());
            evidence.put("expectedStateAfterResume", number == 2 ? "REVIEW" : "MERGED");
            evidence.put("committed", committed);
            samples.add(evidence);
        }
        return Map.of("callsignId", callsignId, "batchId", batchId, "samples", samples,
            "manualContinuationRequired", true);
    }

    private void editQth(Actor actor, String callsignId, String qsoId, String qth) {
        var current = await(qsos.get(actor, callsignId, qsoId));
        var input = new LinkedHashMap<String, Object>();
        input.put("version", current.version());
        input.put("qsoDate", current.qsoDate());
        input.put("timeOn", current.timeOn());
        input.put("stationCallsign", current.stationCallsign());
        input.put("call", current.call());
        input.put("mode", current.mode());
        input.put("band", current.band());
        input.put("freq", current.freq());
        input.put("myCity", current.myCity());
        input.put("gridsquare", current.gridsquare());
        input.put("qth", qth);
        input.put("confirmIncomplete", true);
        await(qsos.edit(actor, callsignId, qsoId, read(input, ApiModels.EditQso.class)));
    }

    private ReactiveExtensionClient interceptMergeDecision(ReactiveExtensionClient delegate, String targetId,
            boolean committed, AtomicBoolean savedDecision, AtomicBoolean injected) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class},
            (proxy, method, args) -> {
                if (!committed && "fetch".equals(method.getName()) && args != null && args.length == 2
                    && args[0] == Qso.class && targetId.equals(args[1]) && savedDecision.get()
                    && injected.compareAndSet(false, true)) {
                    return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "M7 probe: decision saved before QSO write"));
                }
                if ("update".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof ImportEntry entry && entry.getDecision() != null) {
                    if (committed && entry.getState() == ImportEntry.State.MERGED
                        && injected.compareAndSet(false, true)) {
                        return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "M7 probe: merge committed before row receipt"));
                    }
                    try {
                        return ((Mono<?>) method.invoke(delegate, args)).doOnSuccess(ignored -> savedDecision.set(true));
                    } catch (InvocationTargetException error) { throw error.getCause(); }
                }
                try { return method.invoke(delegate, args); }
                catch (InvocationTargetException error) { throw error.getCause(); }
            });
    }

    private ImportService service(ReactiveExtensionClient serviceClient, ImportOperations operations) {
        var reviews = new ImportReviewService(serviceClient, callsigns, access, qsos, mutations,
            new ImportSources(serviceClient), operations, audit);
        return new ImportService(serviceClient, callsigns, activities, access, reviews, originals, operations, audit);
    }

    private ReactiveExtensionClient interceptEntryResultUpdate(ReactiveExtensionClient delegate,
                                                                AtomicInteger failuresLeft,
                                                                AtomicBoolean injected) {
        return (ReactiveExtensionClient) Proxy.newProxyInstance(
            ReactiveExtensionClient.class.getClassLoader(), new Class<?>[] {ReactiveExtensionClient.class},
            (proxy, method, args) -> {
                if ("update".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof ImportEntry entry && entry.getState() == ImportEntry.State.IMPORTED
                    && failuresLeft.compareAndSet(1, 0)) {
                    injected.set(true);
                    return Mono.error(new IllegalStateException("M3 probe: fail before saving imported row result"));
                }
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
            });
    }

    private static byte[] backupSource() {
        return (new String(SOURCE, StandardCharsets.US_ASCII)
            + "<STATION_CALLSIGN:6>BI1KBU<CALL:6>BG1ABD<QSO_DATE:8:D>20261023"
            + "<TIME_ON:4:T>0918<MODE:3:E>FT8<BAND:3:E>20M<FREQ:6:N>14.074<EOR>")
            .getBytes(StandardCharsets.US_ASCII);
    }

    private static Mono<Void> onlyProbePort(
            org.springframework.web.reactive.function.server.ServerRequest request) {
        int port = request.uri().getPort();
        return "127.0.0.1".equals(request.uri().getHost())
            && (port == 8091 || port == 8092 || port == 8095) ? Mono.empty() : Mono.error(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "此探针仅在127.0.0.1:8091/8092/8095可用"));
    }

    private ImportEntry numberedEntry(String batchId, int number) {
        return await(client.get(ImportEntry.class, ImportFiles.name("import-row", batchId + ":" + number)));
    }

    private ImportEntry onlyEntry(String batchId) {
        var result = await(client.listBy(ImportEntry.class,
            ListOptions.builder().andQuery(run.halo.app.extension.index.query.Queries.equal("batchId", batchId)).build(),
            PageRequestImpl.of(1, 2)));
        ensure(result.getTotal() == 1 && result.getItems().size() == 1, "批次逐条结果数量应恰好为一条");
        return result.getItems().getFirst();
    }

    private void verifyAudit(ImportBatch batch, Qso qso) {
        ImportOrigin origin = qso.getImportOrigin();
        ensure(origin.batchId().equals(batch.getMetadata().getName())
            && origin.recordNumber() == 1 && origin.fileSha256().equals(batch.getSpec().sha256())
            && origin.fields().stream().anyMatch(field -> field.name().equals("STATION_CALLSIGN")
                && field.value().equals("BI1KBU")), "QSO持久来源与原始字段不一致");
        var auditEntries = await(AuditProbeSupport.entries(client, AuditWriter.dayOf(qso.getSpec().createdAt())));
        var events = auditEntries.stream().filter(event -> event.objectId().equals(qso.getMetadata().getName())
            && "CREATE_IMPORT".equals(event.action())).toList();
        ensure(events.size() == 1 && events.getFirst().changes().stream().anyMatch(change ->
            "importFileSha256".equals(change.field()) && origin.fileSha256().equals(change.after())),
            "导入QSO审计未唯一记录来源SHA-256");
    }

    private void awaitSyntheticPause(ImportService service, Actor owner, String callsignId, String batchId) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            var view = await(service.get(owner, callsignId, batchId));
            if ("PAUSED".equals(view.state()) && view.reason() != null) { return; }
            try { Thread.sleep(25); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
        }
        throw new AssertionFailure("受控故障后的后台任务未结束");
    }

    private void awaitBatchState(String batchId, ImportBatch.State expected) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (await(client.get(ImportBatch.class, batchId)).getState() == expected) { return; }
            try { Thread.sleep(25); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
        }
        throw new AssertionFailure("人工继续后任务未达到" + expected);
    }

    private Actor nativeActor(String username) {
        var authentication = UsernamePasswordAuthenticationToken.authenticated(username, null, List.of());
        return await(access.currentActor().contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)));
    }

    private static void expectStatus(int expected, Runnable operation) {
        try { operation.run(); }
        catch (ResponseStatusException error) {
            ensure(error.getStatusCode().value() == expected, "访问边界返回了错误状态");
            return;
        }
        throw new AssertionFailure("预期访问被拒绝但操作成功");
    }

    private static FilePart filePart(String filename, byte[] source) {
        return new FilePart() {
            @Override public String filename() { return filename; }
            @Override public String name() { return "file"; }
            @Override public HttpHeaders headers() { return new HttpHeaders(); }
            @Override public Flux<org.springframework.core.io.buffer.DataBuffer> content() {
                return Flux.defer(() -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(source)));
            }
            @Override public Mono<Void> transferTo(java.nio.file.Path destination) { return Mono.empty(); }
        };
    }

    private void check(List<Check> checks, String runId, Instant started, String label,
                       Supplier<Map<String, Object>> action) {
        try {
            checks.add(new Check(label, true, action.get(), null));
        } catch (RuntimeException error) {
            String reason = error instanceof AssertionFailure ? error.getMessage()
                : error instanceof ResponseStatusException status ? "HTTP_" + status.getStatusCode().value()
                    : error.getClass().getSimpleName();
            checks.add(new Check(label, false, Map.of(), reason));
            lastReport = new Report(runId, started, Instant.now(), JVM_START, false, List.copyOf(checks));
            throw new ProbeFailure(lastReport);
        }
    }

    private static String parameter(org.springframework.web.reactive.function.server.ServerRequest request,
                                    String name) {
        return com.bi1kbu.qsl.api.InputText.required(request.queryParam(name).orElse(null), name, 253);
    }

    private static String key() { return UUID.randomUUID().toString(); }
    private static <T> T await(Mono<T> value) { return value.block(WAIT); }
    private static void ensure(boolean condition, String reason) {
        if (!condition) { throw new AssertionFailure(reason); }
    }
    private static <T> T read(Map<String, Object> value, Class<T> type) {
        return JSON.readValue(JSON.writeValueAsString(value), type);
    }
    private static Mono<org.springframework.web.reactive.function.server.ServerResponse> json(HttpStatus status,
                                                                                             Object body) {
        return org.springframework.web.reactive.function.server.ServerResponse.status(status)
            .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(body);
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
