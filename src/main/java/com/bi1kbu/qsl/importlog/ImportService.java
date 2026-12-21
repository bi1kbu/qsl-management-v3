package com.bi1kbu.qsl.importlog;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.adif.AdifDocument;
import com.bi1kbu.qsl.adif.AdifMapper;
import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.ActivityModels;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.bi1kbu.qsl.spi.QsoImportService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class ImportService {
    private static final Logger LOG = LoggerFactory.getLogger(ImportService.class);
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final ActivityService activities;
    private final AccessControl access;
    private final ImportReviewService reviews;
    private final ImportOriginals originals;
    private final ImportOperations operations;
    private final AuditWriter audit;
    private final AdifMapper mapper = new AdifMapper();
    private final Set<String> jobs = ConcurrentHashMap.newKeySet();
    private final String session = UUID.randomUUID().toString();
    private ExecutorService executor;
    private volatile boolean started;

    public ImportService(ReactiveExtensionClient client, CallsignService callsigns,
                         ActivityService activities, AccessControl access, ImportReviewService reviews,
                         ImportOriginals originals, ImportOperations operations, AuditWriter audit) {
        this.client = client; this.callsigns = callsigns; this.activities = activities;
        this.access = access; this.reviews = reviews; this.originals = originals;
        this.operations = operations; this.audit = audit;
    }

    public void start() {
        executor = Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "qsl-adif-import"); thread.setDaemon(true); return thread;
        });
        operations.start();
        started = true;
        // Persisted PREPARING/RUNNING batches are deliberately not scheduled after a restart.
    }

    public void stop() {
        started = false;
        operations.stop();
        if (executor != null) { executor.shutdown(); }
    }

    public Mono<ImportModels.Batch> upload(Actor actor, String callsignId, FilePart part,
                                           ImportFormat format) {
        format.requireFileFormat();
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(DataBufferUtils.join(part.content(), ImportFiles.MAX_BYTES)
                .onErrorMap(DataBufferLimitException.class, error -> ImportFiles.tooLarge()).map(buffer -> {
                try { byte[] bytes = new byte[buffer.readableByteCount()]; buffer.read(bytes); return bytes; }
                finally { DataBufferUtils.release(buffer); }
            })).switchIfEmpty(Mono.error(InputText.invalid("导入文件不能为空")))
            .flatMap(bytes -> operations.run(() -> {
                if (bytes.length == 0) { return Mono.error(InputText.invalid("导入文件不能为空")); }
                String hash = ImportFiles.sha256(bytes);
                // A wrong Cabrillo layout can be corrected by re-uploading the original bytes.
                // Within one layout repeated uploads still reuse the same durable task.
                String identity = callsignId + ":" + hash + (format.cabrillo() ? ":" + format.name() : "");
                String id = ImportFiles.name("import", identity);
                return client.fetch(ImportBatch.class, id).flatMap(batch -> {
                    if (batch.getState() != ImportBatch.State.UPLOADING) { return Mono.just(batch); }
                    if (batch.getFormat() != format) {
                        return Mono.error(conflict("上次上传尚未保存完整，请用原格式重新上传同一文件"));
                    }
                    return parseUpload(bytes, format).flatMap(input -> saveUpload(batch, input, actor));
                }).switchIfEmpty(Mono.defer(() -> {
                    String filename = InputText.required(part.filename(), "文件名", 255);
                    var batch = new ImportBatch();
                    batch.setMetadata(RequestIdentity.metadata(id));
                    batch.setSpec(new ImportBatch.Spec(callsignId, null, hash, filename,
                        actor.username(), Instant.now()));
                    batch.setFormat(format);
                    batch.setState(ImportBatch.State.UPLOADING);
                    return parseUpload(bytes, format).flatMap(input -> {
                        batch.setTotal(input.rows().size());
                        return operations.write(client.create(batch)).flatMap(saved -> saveUpload(saved, input, actor));
                    });
                })).flatMap(this::view);
            }));
    }

    Mono<QsoImportService.Result> submitStructured(Actor actor, QsoImportService.Submission input) {
        return operations.run(() -> {
            if (input == null) { throw InputText.invalid("请提供已核对的通联记录"); }
            String callsignId = InputText.required(input.callsignId(), "呼号实例", 100);
            return callsigns.requireOperation(actor, callsignId, PermissionNode.P02).flatMap(instance -> {
                var plan = StructuredImport.prepare(input, callsignId, instance.getSpec().callsign());
                return client.fetch(ImportBatch.class, plan.batchId()).flatMap(batch -> {
                    if (batch.getFormat() != ImportFormat.STRUCTURED || !plan.digest().equals(batch.getStructuredDigest())
                        || !callsignId.equals(batch.getSpec().callsignId())) {
                        return Mono.error(conflict("此实例同日同名活动已有导入批次，请在系统内核对更正，不能重传覆盖"));
                    }
                    if (batch.getState() != ImportBatch.State.UPLOADING) {
                        return view(batch).map(saved -> structuredResult(saved, true));
                    }
                    return confirmedRunner(batch).flatMap(runner -> finishStructured(runner, plan, batch))
                        .map(saved -> structuredResult(saved, true));
                }).switchIfEmpty(Mono.defer(() -> accountIdentity(actor)
                    .flatMap(identity -> reserveStructured(actor, identity, plan))
                    .flatMap(batch -> finishStructured(actor, plan, batch))
                    .map(saved -> structuredResult(saved, false))));
            });
        });
    }

    private static QsoImportService.Result structuredResult(ImportModels.Batch batch, boolean reused) {
        return new QsoImportService.Result(batch.id(), batch.callsignId(), batch.state(), batch.total(), reused);
    }

    private Mono<ImportBatch> reserveStructured(Actor actor, Instant identity, StructuredImport plan) {
        Instant now = Instant.now();
        var batch = new ImportBatch();
        batch.setMetadata(RequestIdentity.metadata(plan.batchId()));
        batch.setSpec(new ImportBatch.Spec(plan.callsignId(), null, plan.fileSha256(), plan.filename(),
            actor.username(), now));
        batch.setFormat(ImportFormat.STRUCTURED);
        batch.setStructuredDigest(plan.digest());
        batch.setState(ImportBatch.State.UPLOADING);
        batch.setSourceLabel(plan.software());
        batch.setHeaderFields(plan.headers());
        batch.setActivityId(plan.activityId());
        batch.setRunner(actor.username());
        batch.setRunnerIdentity(identity);
        batch.setConfirmedAt(now);
        batch.setTotal(plan.rows().size());
        batch.setPendingAudit(event(batch, actor, "UPLOAD_IMPORT", "upload", List.of(
            new AuditEvent.Change("sha256", null, plan.fileSha256()),
            new AuditEvent.Change("structuredDigest", null, plan.digest()))));
        // Reserve before creating an activity so a retry cannot create a second activity under a new actor.
        if (plan.activityId() == null) { return operations.write(client.create(batch)); }
        return activities.useForQso(actor, plan.callsignId(), plan.activityId(), activity -> {
            if (!plan.activityName().equals(activity.getSpec().name())) {
                return Mono.error(conflict("所选活动名称已变化，请重新选择"));
            }
            return operations.write(client.create(batch));
        });
    }

    private Mono<ImportModels.Batch> finishStructured(Actor actor, StructuredImport plan, ImportBatch batch) {
        return flushAudit(batch).flatMap(saved -> {
            if (plan.activityId() != null) { return Mono.just(saved); }
            String requestId = UUID.nameUUIDFromBytes(plan.batchId().getBytes(StandardCharsets.UTF_8)).toString();
            return activities.create(actor, plan.callsignId(), new ActivityModels.Input(requestId, null,
                plan.activityName(), null, null, null, null, null)).map(activity -> {
                    if (activity.deleted() || activity.auditPending() || !activity.name().equals(plan.activityName())) {
                        throw conflict("新建活动已变化或尚有待补审计，请先核对");
                    }
                    saved.setActivityId(activity.id());
                    return saved;
                });
        }).flatMap(saved -> Flux.range(0, plan.rows().size()).concatMap(index -> {
            var row = preparedRow(index + 1, plan.rows().get(index));
            // The sheet cells are immutable provenance, never exportable ADIF extensions.
            return saveEntry(saved, row, List.of(), null);
        }).then(Mono.defer(() -> {
            saved.setHeaderFields(plan.headers());
            return startConfirmed(saved, actor);
        })));
    }

    private Mono<DraftInput> parseUpload(byte[] bytes, ImportFormat format) {
        return Mono.fromCallable(() -> {
            var document = format.parse(bytes);
            if (!document.issues().isEmpty()) {
                throw InputText.invalid("文件无法按所选格式解析：" + document.issues().getFirst().message());
            }
            if (document.records().isEmpty()) { throw InputText.invalid("文件没有通联条目"); }
            return new DraftInput(document, rows(document, format, true));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<ImportBatch> saveUpload(ImportBatch batch, DraftInput input, Actor actor) {
        if (batch.getTotal() != input.rows().size()) {
            return Mono.error(conflict("重新解析的条数与中断批次不一致，请核对上传文件"));
        }
        var document = input.document();
        var retained = mapper.retainedValuesAll(document, batch.getFormat().mappingFormat());
        // The batch remains unconfirmable until every row exists. Re-upload can fill a partial write.
        return Flux.range(0, input.rows().size()).concatMap(index ->
            saveEntry(batch, input.rows().get(index), retained.get(index), null))
            .then(Mono.defer(() -> {
                batch.setHeaderFields(document.headerFields());
                batch.setDefinitions(document.definitions());
                batch.setState(ImportBatch.State.DRAFT);
                batch.setPendingAudit(event(batch, actor, "UPLOAD_IMPORT", "upload",
                    List.of(new AuditEvent.Change("sha256", null, batch.getSpec().sha256()))));
                return operations.write(client.update(batch)).flatMap(this::flushAudit);
            }));
    }

    public Mono<ImportModels.Batches> list(Actor actor, String callsignId, int page, int size) {
        page(page, size);
        return callsigns.requireAccessible(actor, callsignId).then(client.listBy(ImportBatch.class,
            ListOptions.builder().andQuery(equal("callsignId", callsignId)).build(),
            PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                Sort.Order.asc("metadata.name")))))
            .flatMap(result -> Flux.fromIterable(result.getItems()).concatMap(this::view).collectList()
                .map(items -> new ImportModels.Batches(items, page, size, result.getTotal())));
    }

    public Mono<ImportModels.Batch> get(Actor actor, String callsignId, String id) {
        return readable(actor, callsignId, id).flatMap(this::view);
    }

    public Mono<ImportModels.Preview> preview(Actor actor, String callsignId, String id,
                                              ImportFormat format, int page, int size) {
        page(page, size);
        return readable(actor, callsignId, id).flatMap(batch -> {
            if (batch.getState() != ImportBatch.State.DRAFT) {
                return Mono.error(conflict("已确认的批次请查看持久保存的逐条结果"));
            }
            return draftInput(batch, format).flatMap(input -> {
                var document = input.document();
                var rows = input.rows();
                return readAudit(batch, actor, "PREVIEW_IMPORT").thenReturn(new ImportModels.Preview(
                    rows.stream().skip((long) (page - 1) * size).limit(size).map(row ->
                        new ImportModels.Row(row.number(), ImportModels.Mapping.from(row.mapping()), row.cannotCheckDuplicates()))
                        .toList(), page, size, rows.size(),
                    document.issues(), document.headerFields(), document.definitions(),
                    (int) rows.stream().filter(row -> !row.mapping().valid()).count(),
                    (int) rows.stream().filter(PreparedRow::cannotCheckDuplicates).count(),
                    SourceIdConfig.fieldNames(document)));
            });
        });
    }

    public Mono<ImportModels.Entries> entries(Actor actor, String callsignId, String id, int page, int size) {
        page(page, size);
        return readable(actor, callsignId, id).flatMap(batch -> readAudit(batch, actor, "READ_IMPORT_RESULTS")
            .then(client.listBy(ImportEntry.class, entriesFor(id), PageRequestImpl.of(page, size,
                Sort.by(Sort.Order.asc("number")))))
            .map(result -> new ImportModels.Entries(result.getItems().stream().map(entry ->
                new ImportModels.Entry(entry.getSpec().number(), entry.getState().name(), entry.getQsoId(),
                    entry.getError(), entry.getAttemptedAt(), ImportModels.Mapping.from(entry.getSpec().mapping()),
                    entry.getMetadata().getVersion(), entry.decisionPending(), entry.getSourceIdentity())).toList(),
                page, size, result.getTotal())));
    }

    public Mono<ImportOriginals.OriginalInfo> original(Actor actor, String callsignId, String id) {
        return readable(actor, callsignId, id).flatMap(batch -> {
            String attachment = batch.getSpec().attachmentName();
            return attachment == null ? Mono.just(new ImportOriginals.OriginalInfo(null, false, false, null, null))
                : readAudit(batch, actor, "READ_IMPORT_ORIGINAL").then(originals.info(attachment));
        });
    }

    public Mono<ImportModels.Batch> confirm(Actor actor, String callsignId, String id, ImportModels.Confirm input) {
        return operations.run(() -> writable(actor, callsignId, id).flatMap(batch -> {
            version(batch, input.version());
            if (batch.getState() != ImportBatch.State.DRAFT) { return Mono.error(conflict("此批次当前不可确认")); }
            if (input.format() == null) { return Mono.error(InputText.invalid("请选择文件格式")); }
            input.format().requireFileFormat();
            return callsigns.requireOperation(actor, callsignId, PermissionNode.P02).flatMap(instance -> {
                String selection = InputText.optional(input.activityId(), "活动ID", 100);
                String activityId = selection == null ? instance.getSpec().defaultActivityId() : selection;
                return activities.useForQso(actor, callsignId, activityId, activity ->
                    draftInput(batch, input.format()).flatMap(draft -> {
                        var document = draft.document();
                        if (!document.issues().isEmpty() || document.records().isEmpty()) {
                            return Mono.error(InputText.invalid("文件结构或声明有错误，或没有通联条目，请先核对预览"));
                        }
                        SourceIdConfig.Selection source = SourceIdConfig.validate(
                            input.sourceLibrary(), input.sourceIdField(), document);
                        var rows = draft.rows();
                        if (!input.acknowledgeMissingIdentity() && rows.stream().anyMatch(PreparedRow::cannotCheckDuplicates)) {
                            return Mono.error(InputText.invalid("存在缺少双方呼号、日期或开始时间的条目，须明确确认无法查重"));
                        }
                        return accountIdentity(actor).flatMap(identity -> {
                            batch.setFormat(input.format()); batch.setActivityId(activityId);
                            batch.setSourceLabel(InputText.optional(input.sourceLabel(), "来源标识", 200));
                            batch.setSourceLibrary(source == null ? null : source.library());
                            batch.setSourceIdField(source == null ? null : source.field());
                            batch.setRunner(actor.username()); batch.setRunnerIdentity(identity);
                            batch.setConfirmedAt(Instant.now()); batch.setTotal(rows.size());
                            batch.setHeaderFields(document.headerFields()); batch.setDefinitions(document.definitions());
                            return startConfirmed(batch, actor);
                        });
                    }));
            });
        }));
    }

    private Mono<ImportModels.Batch> startConfirmed(ImportBatch batch, Actor actor) {
        batch.setDeriveBands(true);
        batch.setPrepared(batch.getSpec().attachmentName() == null);
        batch.setState(batch.getPrepared() ? ImportBatch.State.RUNNING : ImportBatch.State.PREPARING);
        batch.setSession(session);
        batch.setPendingAudit(event(batch, actor, "CONFIRM_IMPORT", "confirm",
            List.of(new AuditEvent.Change("activityId", null, batch.getActivityId()),
                new AuditEvent.Change("format", null, batch.getFormat().name()),
                new AuditEvent.Change("sourceLabel", null, batch.getSourceLabel()),
                new AuditEvent.Change("sourceLibrary", null, batch.getSourceLibrary()),
                new AuditEvent.Change("sourceIdField", null, batch.getSourceIdField()))));
        return operations.write(client.update(batch)).flatMap(this::flushAudit)
            .doOnNext(this::launch).flatMap(this::view);
    }

    public Mono<ImportModels.Batch> resume(Actor actor, String callsignId, String id, Long version) {
        return operations.run(() -> writable(actor, callsignId, id).flatMap(batch -> {
            version(batch, version);
            if (jobs.contains(id)) { return Mono.error(conflict("此任务正在后台运行")); }
            if (batch.getState() == ImportBatch.State.UPLOADING) {
                return Mono.error(conflict("上传尚未保存完整，请重新上传同一文件"));
            }
            if (batch.getState() == ImportBatch.State.DRAFT || batch.getState() == ImportBatch.State.COMPLETED) {
                return flushAudit(batch).flatMap(this::view);
            }
            // A currently authorized caller may resume the task, but cannot replace its confirmed runner.
            return confirmedRunner(batch).then(flushAudit(batch)).flatMap(saved -> {
                String previousState = saved.getState().name();
                saved.setSession(session); saved.setReason(null);
                saved.setState(saved.getPrepared() ? ImportBatch.State.RUNNING : ImportBatch.State.PREPARING);
                saved.setPendingAudit(event(saved, actor, "RESUME_IMPORT", "resume:" + UUID.randomUUID(),
                    List.of(new AuditEvent.Change("state", previousState, saved.getState().name()))));
                return operations.write(client.update(saved)).flatMap(this::flushAudit)
                    .doOnNext(this::launch).flatMap(this::view);
            });
        }));
    }

    private void launch(ImportBatch batch) {
        String id = batch.getMetadata().getName();
        if (!started || !jobs.add(id)) { throw conflict("导入进程未就绪或任务已在运行，请刷新后继续"); }
        executor.execute(() -> {
            try { if (started) { execute(id); } }
            catch (Exception failure) {
                LOG.error("Import batch {} paused", id, failure);
                if (started && operations.available()) {
                    try { pause(id, failure).block(); }
                    catch (Exception saveFailure) { LOG.error("Could not persist pause for import batch {}", id, saveFailure); }
                }
            } finally { jobs.remove(id); }
        });
    }

    private void execute(String id) {
        var initial = client.get(ImportBatch.class, id).block();
        if (!initial.getPrepared()) {
            var document = readDocument(initial, initial.getFormat()).block();
            if (!document.issues().isEmpty() || document.records().size() != initial.getTotal()) {
                throw conflict("原件解析结果与已确认预览不一致，请核对批次");
            }
            var preparedRows = rows(document, initial.getFormat(), initial.getDeriveBands());
            var retainedRows = mapper.retainedValuesAll(document, initial.getFormat().mappingFormat());
            for (int index = 0; index < preparedRows.size(); index++) {
                if (!started) { return; }
                var row = preparedRows.get(index);
                var record = document.records().get(index);
                var retained = retainedRows.get(index);
                operations.background(() -> currentRunner(id).flatMap(actor ->
                    saveEntry(initial, row, retained, SourceIdConfig.identity(initial, record)))).block();
            }
            if (!started) { return; }
            operations.background(() -> client.get(ImportBatch.class, id).flatMap(batch -> {
                batch.setPrepared(true); batch.setState(ImportBatch.State.RUNNING);
                return operations.write(client.update(batch));
            })).block();
        }
        for (int number = 1; number <= initial.getTotal() && started; number++) {
            String entryId = ImportFiles.name("import-row", id + ":" + number);
            operations.background(() -> currentRunner(id).flatMap(actor -> client.get(ImportEntry.class, entryId)
                .flatMap(entry -> process(initial, actor, entry)))).block();
        }
        if (!started) { return; }
        operations.background(() -> currentRunner(id).flatMap(actor -> client.get(ImportBatch.class, id).flatMap(batch -> {
            batch.setState(ImportBatch.State.COMPLETED); batch.setReason(null);
            batch.setPendingAudit(event(batch, actor, "COMPLETE_IMPORT", "complete", List.of()));
            return operations.write(client.update(batch)).flatMap(this::flushAudit);
        }))).block();
    }

    private Mono<ImportEntry> saveEntry(ImportBatch batch, PreparedRow row,
            List<AdifRetainedValues.Value> retained, com.bi1kbu.qsl.qso.SourceIdentity identity) {
        String id = batch.getMetadata().getName();
        String entryId = ImportFiles.name("import-row", id + ":" + row.number());
        return client.fetch(ImportEntry.class, entryId).switchIfEmpty(Mono.defer(() -> {
            var entry = new ImportEntry();
            entry.setMetadata(RequestIdentity.metadata(entryId));
            entry.setSpec(new ImportEntry.Spec(id, batch.getSpec().callsignId(), row.number(), row.mapping()));
            entry.setState(row.mapping().valid() ? ImportEntry.State.READY : ImportEntry.State.INVALID);
            entry.setRetainedValues(retained);
            entry.setSourceIdentity(identity);
            return operations.write(client.create(entry));
        }));
    }

    private Mono<ImportEntry> process(ImportBatch batch, Actor actor, ImportEntry entry) {
        if (entry.getState() != ImportEntry.State.READY && entry.getState() != ImportEntry.State.FAILED
            && !entry.decisionPending()) {
            return Mono.just(entry);
        }
        Mono<ImportEntry> begun = entry.getAttemptedAt() == null ? Mono.defer(() -> {
            if (batch.getSpec().attachmentName() == null && batch.getFormat() != ImportFormat.STRUCTURED) {
                entry.setSourceIdentity(SourceIdConfig.identity(batch, entry.getSpec().number(),
                    entry.getSpec().mapping().sourceFields()));
            }
            entry.setAttemptedAt(Instant.now()); return operations.write(client.update(entry));
        }) : Mono.just(entry);
        return begun.flatMap(saved -> reviews.process(batch, actor, saved).onErrorResume(error -> {
                if (!operations.available()) { return Mono.error(error); }
                saved.setState(ImportEntry.State.FAILED); saved.setError(message(error));
                return operations.write(client.update(saved)).then(Mono.error(error));
            }));
    }

    private Mono<Actor> currentRunner(String id) {
        return client.get(ImportBatch.class, id).flatMap(this::confirmedRunner);
    }

    private Mono<Actor> confirmedRunner(ImportBatch batch) {
        if (batch.getRunner() == null || batch.getRunnerIdentity() == null) {
            return Mono.error(conflict("任务原执行者身份不完整，须人工核对"));
        }
        return access.actorFor(batch.getRunner())
            .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.FORBIDDEN
                ? forbidden("原执行者账号不可用，须恢复原执行者账号及权限后继续") : error)
            .switchIfEmpty(Mono.error(forbidden("原执行者账号不存在，须恢复原执行者账号及权限后继续")))
            .flatMap(actor -> accountIdentity(actor)
                .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.FORBIDDEN
                    ? forbidden("原执行者账号不存在或已停用，须恢复原执行者账号及权限后继续") : error)
                .filter(identity -> identity.equals(batch.getRunnerIdentity()))
                .switchIfEmpty(Mono.error(forbidden("原执行者账号身份已变化，不能由同名新账号继续")))
                .then(callsigns.requireOperation(actor, batch.getSpec().callsignId(), PermissionNode.P02)
                    .onErrorMap(ResponseStatusException.class, error -> error.getStatusCode() == HttpStatus.FORBIDDEN
                        ? forbidden("原执行者缺少本实例 P02 权限，须原执行者恢复权限后继续") : error))
                .thenReturn(actor));
    }

    private Mono<ImportBatch> pause(String id, Throwable failure) {
        return operations.background(() -> client.get(ImportBatch.class, id).flatMap(batch -> {
            // Completion is already durable. Its pending audit must retain its original event/time;
            // turning it into a runnable task would create a second, conflicting completion event.
            if (batch.getState() == ImportBatch.State.COMPLETED) { return Mono.just(batch); }
            String previousState = batch.getState().name();
            batch.setState(ImportBatch.State.PAUSED); batch.setReason(message(failure));
            // Preserve any earlier pending audit; its original event must be completed first.
            if (batch.getPendingAudit() == null) {
                batch.setPendingAudit(new AuditEvent(id + ":pause:" + UUID.randomUUID(),
                    Instant.now(), batch.getRunner(), batch.getSpec().callsignId(), "ImportBatch", id,
                    "PAUSE_IMPORT", List.of(new AuditEvent.Change("state", previousState, "PAUSED"),
                        new AuditEvent.Change("reason", null, batch.getReason()))));
            }
            return operations.write(client.update(batch)).flatMap(this::flushAudit);
        }));
    }

    private Mono<ImportBatch> flushAudit(ImportBatch batch) {
        if (batch.getPendingAudit() == null) { return Mono.just(batch); }
        return audit.append(batch.getPendingAudit()).then(Mono.defer(() -> {
            batch.setPendingAudit(null); return operations.write(client.update(batch));
        }));
    }

    private Mono<Instant> accountIdentity(Actor actor) {
        return client.fetch(User.class, actor.username())
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(user -> user.getMetadata().getCreationTimestamp())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "发起账号不存在或已停用")));
    }

    private Mono<AdifDocument> readDocument(ImportBatch batch, ImportFormat format) {
        return originals.read(batch.getSpec().attachmentName()).publishOn(Schedulers.boundedElastic()).map(bytes -> {
            if (!ImportFiles.sha256(bytes).equals(batch.getSpec().sha256())) {
                throw conflict("原件字节与上传时校验值不同，已停止导入，请由超管核对附件");
            }
            return format.parse(bytes);
        });
    }

    private record PreparedRow(int number, AdifMapper.Mapping mapping, boolean cannotCheckDuplicates) { }
    private record DraftInput(AdifDocument document, List<PreparedRow> rows) { }

    private Mono<DraftInput> draftInput(ImportBatch batch, ImportFormat format) {
        if (batch.getSpec().attachmentName() != null) {
            return readDocument(batch, format).map(document -> new DraftInput(document, rows(document, format, true)));
        }
        if (batch.getFormat() != format) {
            return Mono.error(conflict("此批次已按上传时所选格式解析，请按该格式查看预览"));
        }
        return client.listAll(ImportEntry.class, entriesFor(batch.getMetadata().getName()), Sort.by("number"))
            .collectList().map(entries -> {
                if (entries.size() != batch.getTotal()) { throw conflict("批次来源条目不完整，无法继续导入"); }
                var records = new java.util.ArrayList<AdifDocument.Record>(entries.size());
                var rows = new java.util.ArrayList<PreparedRow>(entries.size());
                for (var entry : entries) {
                    var spec = entry.getSpec();
                    if (spec.number() != rows.size() + 1 || !batch.getSpec().callsignId().equals(spec.callsignId())) {
                        throw conflict("批次来源条目的序号或归属不一致，无法继续导入");
                    }
                    rows.add(preparedRow(spec.number(), spec.mapping()));
                    records.add(new AdifDocument.Record(spec.number(), spec.mapping().sourceFields(), List.of()));
                }
                return new DraftInput(new AdifDocument(batch.getHeaderFields(), batch.getDefinitions(), records, List.of()), rows);
            });
    }

    private List<PreparedRow> rows(AdifDocument document, ImportFormat format, boolean deriveBands) {
        var mappings = mapper.mapAll(document, format.mappingFormat(), deriveBands);
        return java.util.stream.IntStream.range(0, document.records().size())
            .mapToObj(index -> preparedRow(document.records().get(index).number(), mappings.get(index))).toList();
    }

    private static PreparedRow preparedRow(int number, AdifMapper.Mapping mapping) {
        return new PreparedRow(number, mapping, mapping.valid() && QsoService.candidateKey(mapping.fields()) == null);
    }

    private Mono<ImportBatch> readable(Actor actor, String callsignId, String id) {
        return callsigns.requireAccessible(actor, callsignId).then(batch(callsignId, id));
    }
    private Mono<ImportBatch> writable(Actor actor, String callsignId, String id) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P02).then(batch(callsignId, id));
    }
    private Mono<ImportBatch> batch(String callsignId, String id) {
        return client.fetch(ImportBatch.class, id).filter(batch -> batch.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此导入批次")));
    }
    private Mono<ImportModels.Batch> view(ImportBatch batch) {
        var counts = new LinkedHashMap<String, Long>();
        return Flux.fromArray(ImportEntry.State.values()).concatMap(state -> client.listBy(ImportEntry.class,
            ListOptions.builder().andQuery(equal("batchId", batch.getMetadata().getName()))
                .andQuery(equal("state", state.name())).build(), PageRequestImpl.of(1, 1))
                .doOnNext(result -> counts.put(state.name(), result.getTotal())))
            .then(Mono.fromSupplier(() -> {
                String state = batch.getState().name(); String reason = batch.getReason();
                if (batch.getState() == ImportBatch.State.UPLOADING) {
                    reason = batch.getFormat() == ImportFormat.STRUCTURED
                        ? "来源尚未保存完整，请通过原接入插件使用同一文件及相同选择重新提交"
                        : "上传尚未保存完整，请选择原格式重新上传同一文件";
                }
                if ((batch.getState() == ImportBatch.State.RUNNING || batch.getState() == ImportBatch.State.PREPARING)
                    && (!session.equals(batch.getSession()) || !jobs.contains(batch.getMetadata().getName()))) {
                    state = "PAUSED"; reason = "进程中断或任务未启动，请检查已保存结果并手动继续";
                }
                var spec = batch.getSpec();
                return new ImportModels.Batch(batch.getMetadata().getName(), batch.getMetadata().getVersion(),
                    spec.callsignId(), spec.filename(), spec.sha256(), spec.attachmentName(), batch.getFormat(),
                    state, reason, batch.getActivityId(), batch.getSourceLabel(), batch.getSourceLibrary(),
                    batch.getSourceIdField(), spec.createdBy(), spec.createdAt(),
                    batch.getRunner(), batch.getConfirmedAt(), batch.getTotal(), batch.getPrepared(),
                    batch.getPendingAudit() != null, counts,
                    batch.getFormat() == ImportFormat.STRUCTURED ? batch.getHeaderFields() : List.of());
            }));
    }
    private Mono<Void> readAudit(ImportBatch batch, Actor actor, String action) {
        return audit.append(event(batch, actor, action, "read:" + UUID.randomUUID(), List.of()));
    }
    private static AuditEvent event(ImportBatch batch, Actor actor, String action, String suffix,
                                    List<AuditEvent.Change> changes) {
        return new AuditEvent(batch.getMetadata().getName() + ":" + suffix, Instant.now(), actor.username(),
            batch.getSpec().callsignId(), "ImportBatch", batch.getMetadata().getName(), action, changes);
    }
    private static ListOptions entriesFor(String id) {
        return ListOptions.builder().andQuery(equal("batchId", id)).build();
    }
    private static void version(ImportBatch batch, Long version) {
        if (version == null || !version.equals(batch.getMetadata().getVersion())) {
            throw conflict("导入任务已变化，请刷新后操作");
        }
    }
    private static void page(int page, int size) {
        if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("分页须从1开始，每页1至100条"); }
    }
    private static String message(Throwable failure) {
        return failure instanceof ResponseStatusException status ? status.getReason()
            : "处理失败，任务已暂停；请核对服务器日志后继续";
    }
    private static ResponseStatusException forbidden(String message) {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, message);
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
