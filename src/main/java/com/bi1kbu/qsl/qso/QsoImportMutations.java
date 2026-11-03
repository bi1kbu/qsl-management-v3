package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** QSO-owned writes for import merging and explicit historical completion. */
@Component
public class QsoImportMutations {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final ActivityService activities;
    private final QsoOperations operations;
    private final AuditWriter audit;

    public QsoImportMutations(ReactiveExtensionClient client, CallsignService callsigns,
                             ActivityService activities, QsoOperations operations, AuditWriter audit) {
        this.client = client; this.callsigns = callsigns; this.activities = activities;
        this.operations = operations; this.audit = audit;
    }

    public record FillResult(String qsoId, List<String> changedFields, boolean replayed) { }
    public record MergePreview(ApiModels.QsoView qso, List<QsoFieldMerge.Diff> fields,
                               List<AdifRetainedValues.Diff> retained, boolean sameSourceVersion,
                               String validationError, String targetRevision) { }

    public Mono<FillResult> fillEmpty(Actor actor, String callsignId, String qsoId, String commandId,
                                      QsoFields patch, String evidence, Instant occurredAt,
                                      boolean confirmFrequencyConflict) {
        String digest = RequestIdentity.digest("fill", qsoId, QsoChanges.creationDigest(patch), evidence,
            Boolean.toString(confirmFrequencyConflict));
        return operations.run(() -> writable(actor, callsignId, qsoId).flatMap(qso -> {
            var receipt = receipt(qso, commandId, digest);
            if (receipt != null) return replay(qso, receipt);
            editable(qso);
            var before = QsoChanges.businessState(qso);
            QsoFields next = validate(QsoFieldMerge.fillEmpty(qso.getSpec().fields(), patch));
            var changes = new ArrayList<>(QsoChanges.between(qso.getSpec().fields(), next));
            List<String> changedFields = changes.stream().map(AuditEvent.Change::field).toList();
            if (changedFields.stream().anyMatch(java.util.Set.of("freq", "band", "freqRx", "bandRx")::contains)) {
                QsoInput.requireFrequencyConfirmation(next, confirmFrequencyConflict);
            }
            if (!changes.isEmpty()) changes.add(new AuditEvent.Change("completionEvidence", null, evidence));
            return save(qso, actor, next, commandId, digest, occurredAt, "FILL_EMPTY", changes, changedFields, before);
        }));
    }

    /** Reads an already committed command using the current restorer's access, retaining its original audit identity. */
    public Mono<FillResult> recover(Actor actor, String callsignId, String qsoId, String commandId) {
        return operations.run(() -> writable(actor, callsignId, qsoId).flatMap(qso -> {
            var receipt = qso.getMutationReceipts().stream().filter(item -> item.commandId().equals(commandId)).findFirst();
            return receipt.isPresent() ? replay(qso, receipt.get()) : Mono.empty();
        }));
    }

    public Mono<MergePreview> preview(Actor actor, String callsignId, String qsoId, QsoFields incoming,
                                      ImportOrigin origin, SourceIdentity identity,
                                      List<AdifRetainedValues.Value> incomingValues,
                                      List<AdifRetainedValues.Value> legacyValues) {
        return operations.run(() -> writable(actor, callsignId, qsoId).map(qso -> {
            editable(qso);
            boolean seen = seenSource(qso, identity, incoming, incomingValues);
            var fields = QsoFieldMerge.preview(qso.getSpec().fields(), incoming);
            var retained = AdifRetainedValues.preview(values(qso, legacyValues), incomingValues);
            String error = null;
            if (!seen) {
                try {
                    var next = validate(fields.fields());
                    confirmChangedFrequency(qso.getSpec().fields(), next, false);
                } catch (ResponseStatusException invalid) { error = invalid.getReason(); }
            }
            return new MergePreview(ApiModels.QsoView.from(qso), seen ? List.of() : fields.differences(),
                seen ? List.of() : retained.differences(), seen, error, qso.getBusinessRevision());
        }));
    }

    public Mono<FillResult> merge(Actor actor, String callsignId, String qsoId, String expectedRevision,
                                  String commandId, QsoFields incoming, ImportOrigin origin,
                                  SourceIdentity identity, List<AdifRetainedValues.Value> incomingValues,
                                  List<AdifRetainedValues.Value> legacyValues,
                                  Map<String, QsoFieldMerge.Choice> fieldChoices,
                                  Map<String, AdifRetainedValues.Choice> retainedChoices,
                                  boolean confirmFrequencyConflict, Instant occurredAt) {
        String digest = RequestIdentity.digest("merge", qsoId, Objects.toString(expectedRevision, ""),
            origin.batchId(), Integer.toString(origin.recordNumber()), sourceVersion(identity, incoming, incomingValues),
            new TreeMap<>(fieldChoices).toString(), new TreeMap<>(retainedChoices).toString(),
            Boolean.toString(confirmFrequencyConflict));
        return operations.run(() -> writable(actor, callsignId, qsoId).flatMap(qso -> {
            var receipt = receipt(qso, commandId, digest);
            if (receipt != null) return replay(qso, receipt);
            editable(qso);
            if (expectedRevision == null || qso.getBusinessRevision() == null
                || !expectedRevision.equals(qso.getBusinessRevision())) {
                throw conflict("通联业务修订已变化或缺失，请重新预览后确认");
            }
            var before = QsoChanges.businessState(qso);
            return ensureBinding(callsignId, qsoId, identity).then(Mono.defer(() -> {
                boolean seen = seenSource(qso, identity, incoming, incomingValues);
                QsoFields next;
                List<AdifRetainedValues.Value> nextValues;
                try {
                    if (seen && (!fieldChoices.isEmpty() || !retainedChoices.isEmpty())) {
                        throw InputText.invalid("此来源版本已处理，不能借重试重新覆盖当前值");
                    }
                    next = seen ? qso.getSpec().fields()
                        : QsoFieldMerge.resolve(qso.getSpec().fields(), incoming, fieldChoices);
                    nextValues = seen ? values(qso, legacyValues)
                        : AdifRetainedValues.resolve(AdifRetainedValues.preview(values(qso, legacyValues), incomingValues), retainedChoices);
                } catch (IllegalArgumentException invalid) { throw InputText.invalid(invalid.getMessage()); }
                if (!seen) {
                    next = validate(next);
                    confirmChangedFrequency(qso.getSpec().fields(), next, confirmFrequencyConflict);
                }
                var changes = new ArrayList<>(QsoChanges.between(qso.getSpec().fields(), next));
                retainedChanges(values(qso, legacyValues), nextValues, changes);
                List<String> changedFields = changes.stream().map(AuditEvent.Change::field).toList();
                qso.setRetainedValues(nextValues);
                addSource(qso, origin, identity, sourceVersion(identity, incoming, incomingValues), changes);
                return save(qso, actor, next, commandId, digest, occurredAt,
                    seen ? "REPEAT_IMPORT" : "MERGE_IMPORT", changes, changedFields, before);
            }));
        }));
    }

    public Mono<FillResult> create(Actor actor, String callsignId, String activityId, String qsoId,
                                   String commandId, QsoFields fields, ImportOrigin origin,
                                   SourceIdentity identity, List<AdifRetainedValues.Value> values, Instant occurredAt) {
        String digest = RequestIdentity.digest("import-create", qsoId, activityId, origin.batchId(),
            Integer.toString(origin.recordNumber()), sourceVersion(identity, fields, values));
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(client.fetch(Qso.class, qsoId)).flatMap(qso -> {
                if (!callsignId.equals(qso.getSpec().callsignId())) throw conflict("通联编号已被其他实例使用");
                var receipt = receipt(qso, commandId, digest);
                if (receipt != null) return replay(qso, receipt);
                // Published M3-02 tasks may already have created the row before their result was saved.
                if (!sameRow(qso.getImportOrigin(), origin)) throw conflict("通联编号已对应另一来源");
                if (qso.getDeleted()) throw conflict("原导入通联已软删除，保留原记录并转人工核对");
                Mono<Qso> recovered = qso.getPendingAudit() != null && "CREATE_IMPORT".equals(qso.getPendingAudit().action())
                    ? flush(qso) : Mono.just(qso);
                return recovered.flatMap(saved -> ensureBinding(callsignId, qsoId, identity).then(Mono.defer(() -> {
                    if (saved.getPendingAudit() != null || saved.getPendingReference() != null) {
                        throw conflict("通联存在后续审计或共享资料待办，请先完成");
                    }
                    var before = QsoChanges.businessState(saved);
                    var changes = new ArrayList<AuditEvent.Change>();
                    addSource(saved, origin, identity, sourceVersion(identity, fields, values), changes);
                    if (saved.getRetainedValues() == null) saved.setRetainedValues(values);
                    return save(saved, actor, saved.getSpec().fields(), commandId, digest, occurredAt,
                        "CONTINUE_IMPORT", changes, List.of(), before);
                })));
            }).switchIfEmpty(Mono.defer(() -> ensureBinding(callsignId, qsoId, identity)
                .then(activities.useForQso(actor, callsignId, activityId, activity -> {
                    var qso = new Qso();
                    qso.setMetadata(RequestIdentity.metadata(qsoId));
                    qso.setSpec(new Qso.Spec(callsignId, activityId, fields, actor.username(), occurredAt,
                        actor.username(), occurredAt));
                    qso.setActivityName(activity.getSpec().name());
                    qso.setCreationDigest(QsoChanges.creationDigest(fields, activityId));
                    qso.setImportOrigin(origin); qso.setRetainedValues(values);
                    var changes = new ArrayList<>(QsoChanges.between(null, fields));
                    changes.add(new AuditEvent.Change("activityId", null, activityId));
                    addSource(qso, origin, identity, sourceVersion(identity, fields, values), changes);
                    List<String> changed = changes.stream().map(AuditEvent.Change::field).toList();
                    QsoChanges.revise(qso);
                    qso.setMutationReceipts(List.of(new QsoMutationReceipt(commandId, digest, changed)));
                    qso.setPendingAudit(event(qso, actor, commandId, occurredAt, "CREATE_IMPORT", changes));
                    return operations.write(client.create(qso)).flatMap(this::flush)
                        .map(saved -> new FillResult(qsoId, changed, false));
                })))));
    }

    private Mono<Qso> writable(Actor actor, String callsignId, String qsoId) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(client.fetch(Qso.class, qsoId).filter(qso -> callsignId.equals(qso.getSpec().callsignId()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此通联记录"))));
    }

    private Mono<Void> ensureBinding(String callsignId, String qsoId, SourceIdentity identity) {
        if (identity == null) return Mono.empty();
        return client.listBy(Qso.class, ListOptions.builder().andQuery(equal("sourceKeys", identity.key(callsignId))).build(),
            PageRequestImpl.of(1, 1)).flatMap(found -> found.getItems().stream()
                .anyMatch(qso -> !qsoId.equals(qso.getMetadata().getName()))
                ? Mono.error(conflict("此来源记录 ID 已关联另一条通联，不能重新绑定")) : Mono.empty());
    }

    private Mono<FillResult> save(Qso qso, Actor actor, QsoFields next, String commandId, String digest,
                                 Instant occurredAt, String action, List<AuditEvent.Change> changes,
                                 List<String> changedFields, QsoChanges.BusinessState before) {
        if (!changes.isEmpty()) {
            var spec = qso.getSpec();
            if (qso.getCreationDigest() == null) qso.setCreationDigest(QsoChanges.creationDigest(spec.fields()));
            if (!Objects.equals(spec.fields().callSubject(), next.callSubject())) qso.setContactProfileId(null);
            qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), next, spec.createdBy(), spec.createdAt(),
                actor.username(), occurredAt));
            qso.setPendingAudit(event(qso, actor, commandId, occurredAt, action, changes));
        }
        QsoChanges.reviseIfChanged(qso, before);
        var receipts = new ArrayList<>(qso.getMutationReceipts());
        receipts.add(new QsoMutationReceipt(commandId, digest, changedFields)); qso.setMutationReceipts(receipts);
        return operations.write(client.update(qso)).flatMap(this::flush)
            .map(saved -> new FillResult(saved.getMetadata().getName(), changedFields, false));
    }

    private Mono<FillResult> replay(Qso qso, QsoMutationReceipt receipt) {
        Mono<Qso> recorded = qso.getPendingAudit() != null && eventId(receipt.commandId()).equals(qso.getPendingAudit().id())
            ? flush(qso) : Mono.just(qso);
        return recorded.map(saved -> new FillResult(saved.getMetadata().getName(), receipt.changedFields(), true));
    }

    private static QsoMutationReceipt receipt(Qso qso, String commandId, String digest) {
        var receipt = qso.getMutationReceipts().stream().filter(item -> item.commandId().equals(commandId)).findFirst().orElse(null);
        if (receipt != null && !receipt.digest().equals(digest)) throw conflict("同一操作编号不能用于另一份修改内容");
        return receipt;
    }

    private Mono<Qso> flush(Qso qso) {
        if (qso.getPendingAudit() == null) return Mono.just(qso);
        return audit.append(qso.getPendingAudit()).then(Mono.defer(() -> {
            qso.setPendingAudit(null); return operations.write(client.update(qso));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "通联已保存，审计追加或确认尚未完成；请继续原任务，勿重复新建", error));
    }

    private static void editable(Qso qso) {
        if (qso.getDeleted()) throw conflict("来源关联的通联已软删除，不能合并、补空或自动重建");
        if (qso.getPendingAudit() != null || qso.getPendingReference() != null) throw conflict("通联存在审计或共享资料待办，请先完成");
    }

    private static QsoFields validate(QsoFields fields) {
        // Merge and fill retain unknown current facts; neither action clears an existing value.
        return QsoInput.validateHistorical(QsoInput.from(fields));
    }

    private static void confirmChangedFrequency(QsoFields before, QsoFields after, boolean confirmed) {
        if (QsoChanges.between(before, after).stream().anyMatch(change ->
            java.util.Set.of("freq", "band", "freqRx", "bandRx").contains(change.field()))) {
            QsoInput.requireFrequencyConfirmation(after, confirmed);
        }
    }

    private static List<AdifRetainedValues.Value> values(Qso qso, List<AdifRetainedValues.Value> legacy) {
        return qso.getRetainedValues() == null ? legacy : qso.getRetainedValues();
    }

    private static boolean seenSource(Qso qso, SourceIdentity identity, QsoFields fields, List<AdifRetainedValues.Value> values) {
        return identity != null && qso.getImportedSourceVersions().contains(sourceVersion(identity, fields, values));
    }

    public static String sourceVersion(SourceIdentity identity, QsoFields fields, List<AdifRetainedValues.Value> values) {
        var parts = new ArrayList<String>();
        parts.add(identity == null ? null : identity.library()); parts.add(identity == null ? null : identity.recordId());
        parts.add(QsoChanges.creationDigest(fields));
        values.stream().sorted(java.util.Comparator.comparing(v -> v.field().name().toUpperCase(java.util.Locale.ROOT)))
            .forEach(value -> parts.add(AdifRetainedValues.semanticKey(value)));
        return RequestIdentity.digest(parts.toArray(String[]::new));
    }

    private static void addSource(Qso qso, ImportOrigin origin, SourceIdentity identity, String sourceVersion,
                                  List<AuditEvent.Change> changes) {
        if (!sameRow(qso.getImportOrigin(), origin) && qso.getMergedOrigins().stream().noneMatch(old -> sameRow(old, origin))) {
            var sources = new ArrayList<>(qso.getMergedOrigins()); sources.add(origin); qso.setMergedOrigins(sources);
        }
        if (identity != null) {
            if (qso.getSourceIdentities().stream().noneMatch(old -> old.key(qso.getSpec().callsignId()).equals(identity.key(qso.getSpec().callsignId())))) {
                var identities = new ArrayList<>(qso.getSourceIdentities()); identities.add(identity); qso.setSourceIdentities(identities);
            }
            if (!qso.getImportedSourceVersions().contains(sourceVersion)) {
                var versions = new ArrayList<>(qso.getImportedSourceVersions()); versions.add(sourceVersion); qso.setImportedSourceVersions(versions);
            }
            changes.add(new AuditEvent.Change("sourceLibrary", null, identity.library()));
            changes.add(new AuditEvent.Change("sourceRecordId", null, identity.recordId()));
        }
        changes.add(new AuditEvent.Change("importBatchId", null, origin.batchId()));
        changes.add(new AuditEvent.Change("importRecordNumber", null, Integer.toString(origin.recordNumber())));
        changes.add(new AuditEvent.Change("importFileSha256", null, origin.fileSha256()));
        changes.add(new AuditEvent.Change("importFilename", null, origin.filename()));
    }

    private static void retainedChanges(List<AdifRetainedValues.Value> before, List<AdifRetainedValues.Value> after,
                                         List<AuditEvent.Change> changes) {
        for (var value : after) {
            var previous = before.stream().filter(old -> old.field().name().equalsIgnoreCase(value.field().name())).findFirst().orElse(null);
            if (!Objects.equals(previous, value)) changes.add(new AuditEvent.Change("source." + value.field().name(),
                previous == null ? null : previous.toString(), value.toString()));
        }
    }

    public static List<String> importBatchIds(Qso qso) {
        var ids = new ArrayList<String>();
        if (qso.getImportOrigin() != null) ids.add(qso.getImportOrigin().batchId());
        qso.getMergedOrigins().forEach(origin -> ids.add(origin.batchId()));
        return ids.stream().distinct().toList();
    }
    public static List<String> sourceKeys(Qso qso) {
        return qso.getSourceIdentities().stream().map(identity -> identity.key(qso.getSpec().callsignId())).distinct().toList();
    }
    private static boolean sameRow(ImportOrigin left, ImportOrigin right) {
        return left != null && left.batchId().equals(right.batchId()) && left.recordNumber() == right.recordNumber()
            && left.fileSha256().equals(right.fileSha256());
    }
    private static String eventId(String commandId) { return "qso-command:" + commandId; }
    private static AuditEvent event(Qso qso, Actor actor, String commandId, Instant at, String action, List<AuditEvent.Change> changes) {
        return new AuditEvent(eventId(commandId), at, actor.username(), qso.getSpec().callsignId(), "Qso",
            qso.getMetadata().getName(), action, changes);
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
