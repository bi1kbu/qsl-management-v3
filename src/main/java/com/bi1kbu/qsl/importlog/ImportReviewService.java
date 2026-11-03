package com.bi1kbu.qsl.importlog;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.adif.AdifRetainedValues;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoFieldMerge;
import com.bi1kbu.qsl.qso.QsoImportMutations;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Coordinates one durable source-row decision. All callers serialize transitions through ImportOperations. */
@Component
public class ImportReviewService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AccessControl access;
    private final QsoService qsos;
    private final QsoImportMutations mutations;
    private final ImportSources sources;
    private final ImportOperations operations;
    private final AuditWriter audit;

    public ImportReviewService(ReactiveExtensionClient client, CallsignService callsigns, AccessControl access,
            QsoService qsos, QsoImportMutations mutations, ImportSources sources,
            ImportOperations operations, AuditWriter audit) {
        this.client = client; this.callsigns = callsigns; this.access = access; this.qsos = qsos;
        this.mutations = mutations; this.sources = sources; this.operations = operations; this.audit = audit;
    }

    public Mono<ImportEntry> process(ImportBatch batch, Actor actor, ImportEntry entry) {
        if (entry.decisionPending()) return apply(batch, actor, entry);
        if (entry.getState() != ImportEntry.State.READY && entry.getState() != ImportEntry.State.FAILED) return flush(entry);
        // A published M3-02 task may have written the QSO but not its row outcome.
        String stableId = newQsoId(entry);
        return client.fetch(Qso.class, stableId).flatMap(existing -> prepare(batch, actor, entry,
                ImportReviewModels.Action.NEW, stableId, null, Map.of(), Map.of(), false, ImportEntry.State.IMPORTED))
            .switchIfEmpty(Mono.defer(() -> bound(batch, entry).flatMap(target -> {
                if (target.getDeleted()) return review(entry, "来源 ID 关联的通联已软删除；保留关联，本条只能跳过");
                return preview(actor, batch, entry, target).flatMap(preview -> {
                    boolean conflict = preview.fields().stream().anyMatch(diff -> diff.kind() == QsoFieldMerge.DiffKind.CONFLICT)
                        || preview.retained().stream().anyMatch(diff -> diff.kind() == AdifRetainedValues.Kind.CONFLICT);
                    if (conflict || preview.validationError() != null) return review(entry, "来源记录与当前通联存在差异，请逐项核对");
                    return prepare(batch, actor, entry, ImportReviewModels.Action.MERGE, target.getMetadata().getName(),
                        preview.targetRevision(), Map.of(), Map.of(), false,
                        preview.sameSourceVersion() ? ImportEntry.State.DUPLICATE : ImportEntry.State.MERGED);
                });
            }).switchIfEmpty(Mono.defer(() -> similar(batch, entry, 1, 1, true).flatMap(matches -> matches.total() > 0
                ? review(entry, "发现呼号及开始分钟相同的候选；这不能证明是同一次通联，请人工核对")
                : prepare(batch, actor, entry, ImportReviewModels.Action.NEW, stableId, null,
                    Map.of(), Map.of(), false, ImportEntry.State.IMPORTED))))));
    }

    public Mono<ImportReviewModels.Review> review(Actor actor, String callsignId, String batchId, int number,
            String targetId, int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw InputText.invalid("分页须从1开始，每页1至100条");
        return operations.run(() -> writable(actor, callsignId, batchId).flatMap(batch -> entry(batch, number).flatMap(entry ->
            bound(batch, entry).map(target -> java.util.Optional.of(target)).defaultIfEmpty(java.util.Optional.empty())
                .flatMap(binding -> {
                    if (entry.decisionPending()) {
                        return Mono.just(new ImportReviewModels.Review(number, entry.getMetadata().getVersion(),
                            entry.getState().name(), entry.getError(), true, entry.getSourceIdentity(), binding.isPresent(),
                            binding.map(Qso::getDeleted).orElse(false), null, null,
                            new ImportReviewModels.Candidates(List.of(), page, size, 0)));
                    }
                    if (!entry.getSpec().mapping().valid()) throw InputText.invalid("此条包含无效来源字段，请修正文件后重新导入");
                    Qso target = binding.orElse(null);
                    if (target != null && target.getDeleted()) {
                        return callsigns.requireAccessible(actor, callsignId)
                            .flatMap(instance -> callsigns.permissions(actor, instance))
                            .map(granted -> new ImportReviewModels.Review(number, entry.getMetadata().getVersion(),
                                entry.getState().name(), entry.getError(), entry.decisionPending(), entry.getSourceIdentity(),
                                true, true, granted.p02Manage() ? ApiModels.QsoView.from(target) : null, null,
                                new ImportReviewModels.Candidates(List.of(), page, size, 0)));
                    }
                    String selected = InputText.optional(targetId, "目标通联ID", 100);
                    if (target != null && selected != null && !selected.equals(target.getMetadata().getName())) {
                        return Mono.error(conflict("来源 ID 已关联通联，不能改选另一条记录"));
                    }
                    Mono<Qso> chosen = target != null ? Mono.just(target)
                        : selected == null ? Mono.empty() : target(callsignId, selected);
                    return similar(batch, entry, page, size, false).flatMap(candidates -> chosen
                        .flatMap(qso -> preview(actor, batch, entry, qso))
                        .map(value -> new ImportReviewModels.Review(number, entry.getMetadata().getVersion(),
                            entry.getState().name(), entry.getError(), entry.decisionPending(), entry.getSourceIdentity(),
                            binding.isPresent(), false, null, value, candidates))
                        .switchIfEmpty(Mono.fromSupplier(() -> new ImportReviewModels.Review(number, entry.getMetadata().getVersion(),
                            entry.getState().name(), entry.getError(), entry.decisionPending(), entry.getSourceIdentity(),
                            false, false, null, null, candidates))));
                }))));
    }

    public Mono<ImportModels.Entry> resolve(Actor actor, String callsignId, String batchId, int number,
            ImportReviewModels.Resolve input) {
        return operations.run(() -> writable(actor, callsignId, batchId).flatMap(batch -> entry(batch, number).flatMap(entry -> {
            version(entry, input.version());
            if (entry.decisionPending()) return Mono.error(conflict("此条已有未完成操作，请继续原操作"));
            if (entry.getState() != ImportEntry.State.REVIEW) return Mono.error(conflict("仅待核对条目可办理"));
            if (input.action() == null) throw InputText.invalid("请选择合并、新建或跳过");
            Map<String, QsoFieldMerge.Choice> fieldChoices = input.fieldChoices() == null ? Map.of() : input.fieldChoices();
            Map<String, AdifRetainedValues.Choice> retainedChoices = input.retainedChoices() == null ? Map.of() : input.retainedChoices();
            return bound(batch, entry).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty()).flatMap(binding -> {
                if (input.action() == ImportReviewModels.Action.SKIP) return prepare(batch, actor, entry,
                    input.action(), null, null, Map.of(), Map.of(), false, ImportEntry.State.SKIPPED);
                if (binding.isPresent() && binding.get().getDeleted()) throw conflict("关联通联已软删除，本条只能跳过");
                if (input.action() == ImportReviewModels.Action.NEW) {
                    if (binding.isPresent()) throw conflict("来源 ID 已关联通联，不能另建或重绑");
                    return prepare(batch, actor, entry, input.action(), newQsoId(entry), null,
                        Map.of(), Map.of(), input.confirmFrequencyConflict(), ImportEntry.State.IMPORTED);
                }
                String selected = InputText.required(input.targetId(), "目标通联ID", 100);
                if (input.targetVersion() == null) throw InputText.invalid("请先预览目标通联的差异");
                if (binding.isPresent() && !selected.equals(binding.get().getMetadata().getName())) {
                    throw conflict("来源 ID 已关联另一条通联，不能重新绑定");
                }
                return target(callsignId, selected).flatMap(target -> preview(actor, batch, entry, target))
                    .flatMap(preview -> {
                        if (!Objects.equals(input.targetVersion(), preview.qso().version())) {
                            throw conflict("目标通联已变化，请重新预览并核对差异");
                        }
                        return prepare(batch, actor, entry, input.action(), selected, preview.targetRevision(),
                            fieldChoices, retainedChoices, input.confirmFrequencyConflict(),
                            preview.sameSourceVersion() ? ImportEntry.State.DUPLICATE : ImportEntry.State.MERGED);
                    });
            });
        }))).map(ImportReviewService::view);
    }

    public Mono<ImportModels.Entry> resume(Actor actor, String callsignId, String batchId, int number, Long version) {
        return operations.run(() -> writable(actor, callsignId, batchId).flatMap(batch -> entry(batch, number).flatMap(entry -> {
            version(entry, version);
            if (!entry.decisionPending()) return flush(entry);
            return apply(batch, actor, entry);
        }))).map(ImportReviewService::view);
    }

    private Mono<ImportEntry> prepare(ImportBatch batch, Actor actor, ImportEntry entry,
            ImportReviewModels.Action action, String targetId, String targetRevision,
            Map<String, QsoFieldMerge.Choice> choices, Map<String, AdifRetainedValues.Choice> retained,
            boolean confirmFrequencyConflict, ImportEntry.State outcome) {
        if (choices.values().stream().anyMatch(Objects::isNull) || retained.values().stream().anyMatch(Objects::isNull)) {
            throw InputText.invalid("每个冲突都须明确选择已有值或导入值");
        }
        return accountIdentity(actor).flatMap(identity -> {
            Instant now = Instant.now();
            entry.setDecision(new ImportReviewModels.Decision("import-row:" + entry.getMetadata().getName() + ":" + UUID.randomUUID(),
                action, targetId, targetRevision, Map.copyOf(choices), Map.copyOf(retained), confirmFrequencyConflict,
                actor.username(), identity, now, outcome));
            entry.setAttemptedAt(now);
            return operations.write(client.update(entry)).flatMap(saved -> apply(batch, actor, saved));
        });
    }

    private Mono<ImportEntry> apply(ImportBatch batch, Actor currentActor, ImportEntry entry) {
        var decision = entry.getDecision();
        // A pending audit can outlive the decision that produced it.
        if (decision == null) return flush(entry);
        if (decision.action() == ImportReviewModels.Action.SKIP) return finish(entry);
        String callsignId = batch.getSpec().callsignId();
        // A committed command wins over changed permissions, a later edit, or a later soft deletion.
        return client.fetch(Qso.class, decision.targetId())
            .flatMap(qso -> mutations.recover(currentActor, callsignId, decision.targetId(), decision.commandId()))
            .switchIfEmpty(Mono.defer(() -> access.actorFor(decision.actor()).flatMap(actor -> accountIdentity(actor)
                .filter(decision.actorIdentity()::equals)
                .switchIfEmpty(Mono.error(conflict("原操作账号身份已变化，不能按原身份继续未写入条目")))
                .then(sources.values(batch, entry)).flatMap(values -> {
                    if (decision.action() == ImportReviewModels.Action.NEW) return mutations.create(actor, callsignId,
                        batch.getActivityId(), decision.targetId(), decision.commandId(), entry.getSpec().mapping().fields(),
                        ImportSources.origin(batch, entry), entry.getSourceIdentity(), values, decision.occurredAt());
                    return target(callsignId, decision.targetId()).flatMap(qso -> sources.values(qso))
                        .flatMap(legacy -> mutations.merge(actor, callsignId, decision.targetId(), decision.targetRevision(),
                            decision.commandId(), entry.getSpec().mapping().fields(), ImportSources.origin(batch, entry),
                            entry.getSourceIdentity(), values, legacy, decision.fieldChoices(), decision.retainedChoices(),
                            decision.confirmFrequencyConflict(), decision.occurredAt()));
                }))))
            .onErrorResume(ResponseStatusException.class, error -> {
                // Validation/version failures prove this command did not commit. Permit a fresh preview/choice.
                if (error.getStatusCode().value() == 400 || error.getStatusCode().value() == 409) {
                    entry.setDecision(null); entry.setState(ImportEntry.State.REVIEW); entry.setError(error.getReason());
                    return operations.write(client.update(entry)).then(Mono.empty());
                }
                return Mono.error(error);
            }).flatMap(result -> finish(entry)).switchIfEmpty(Mono.just(entry));
    }

    private Mono<ImportEntry> finish(ImportEntry entry) {
        var decision = entry.getDecision();
        entry.setState(decision.outcome()); entry.setQsoId(decision.targetId()); entry.setError(null);
        entry.setPendingAudit(new AuditEvent(decision.commandId() + ":result", decision.occurredAt(), decision.actor(),
            entry.getSpec().callsignId(), "ImportEntry", entry.getMetadata().getName(),
            "RESOLVE_IMPORT_" + decision.action().name(), List.of(
                new AuditEvent.Change("state", "REVIEW", decision.outcome().name()),
                new AuditEvent.Change("qsoId", null, decision.targetId()),
                new AuditEvent.Change("importBatchId", null, entry.getSpec().batchId()),
                new AuditEvent.Change("importRecordNumber", null, Integer.toString(entry.getSpec().number())))));
        return operations.write(client.update(entry)).flatMap(this::flush);
    }
    private Mono<ImportEntry> flush(ImportEntry entry) {
        if (entry.getPendingAudit() == null) return Mono.just(entry);
        return audit.append(entry.getPendingAudit()).then(Mono.defer(() -> {
            entry.setPendingAudit(null); return operations.write(client.update(entry));
        }));
    }
    private Mono<ImportEntry> review(ImportEntry entry, String reason) {
        entry.setState(ImportEntry.State.REVIEW); entry.setError(reason);
        return operations.write(client.update(entry));
    }
    private Mono<QsoImportMutations.MergePreview> preview(Actor actor, ImportBatch batch, ImportEntry entry, Qso target) {
        return Mono.zip(sources.values(batch, entry), sources.values(target)).flatMap(values -> mutations.preview(actor,
            batch.getSpec().callsignId(), target.getMetadata().getName(), entry.getSpec().mapping().fields(),
            ImportSources.origin(batch, entry), entry.getSourceIdentity(), values.getT1(), values.getT2()));
    }
    private Mono<Qso> bound(ImportBatch batch, ImportEntry entry) {
        if (entry.getSourceIdentity() == null) return Mono.empty();
        return client.listBy(Qso.class, ListOptions.builder()
            .andQuery(equal("sourceKeys", entry.getSourceIdentity().key(batch.getSpec().callsignId()))).build(),
            PageRequestImpl.of(1, 1)).flatMap(result -> Mono.justOrEmpty(result.getItems().stream().findFirst()));
    }
    private Mono<ImportReviewModels.Candidates> similar(ImportBatch batch, ImportEntry entry, int page, int size, boolean includeDeleted) {
        String key = QsoService.candidateKey(entry.getSpec().mapping().fields());
        if (key == null) return Mono.just(new ImportReviewModels.Candidates(List.of(), page, size, 0));
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", batch.getSpec().callsignId()))
            .andQuery(equal("candidateKey", key));
        if (!includeDeleted) options.andQuery(equal("deleted", "false"));
        return client.listBy(Qso.class, options.build(), PageRequestImpl.of(page, size, Sort.by("metadata.name")))
            .map(result -> new ImportReviewModels.Candidates(includeDeleted ? List.of()
                : result.getItems().stream().map(ApiModels.QsoView::from).toList(), page, size, result.getTotal()));
    }
    private Mono<Qso> target(String callsignId, String id) {
        return client.fetch(Qso.class, id).filter(qso -> qso.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此通联记录")));
    }
    private Mono<ImportBatch> writable(Actor actor, String callsignId, String id) {
        return callsigns.requireOperation(actor, callsignId, PermissionNode.P02).then(client.fetch(ImportBatch.class, id)
            .filter(batch -> batch.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此导入批次"))));
    }
    private Mono<ImportEntry> entry(ImportBatch batch, int number) {
        if (!batch.getPrepared()) throw conflict("导入条目尚未准备完成");
        return client.fetch(ImportEntry.class, ImportFiles.name("import-row", batch.getMetadata().getName() + ":" + number))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "不存在此导入条目")));
    }
    private Mono<Instant> accountIdentity(Actor actor) {
        return client.fetch(User.class, actor.username())
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(user -> user.getMetadata().getCreationTimestamp())
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "操作账号不存在或已停用")));
    }
    public Mono<ImportReviewModels.Sources> sources(Actor actor, String callsignId, String qsoId) {
        return qsos.get(actor, callsignId, qsoId).then(target(callsignId, qsoId)).flatMap(qso -> sources.values(qso).map(values -> {
            var origins = new ArrayList<>(qso.getMergedOrigins());
            if (qso.getImportOrigin() != null) origins.addFirst(qso.getImportOrigin());
            return new ImportReviewModels.Sources(origins, qso.getSourceIdentities(), values);
        }));
    }
    private static String newQsoId(ImportEntry entry) {
        return ImportFiles.name("qso-import", entry.getSpec().batchId() + ":" + entry.getSpec().number());
    }
    private static void version(ImportEntry entry, Long version) {
        if (version == null || !Objects.equals(version, entry.getMetadata().getVersion())) throw conflict("导入条目已变化，请刷新后操作");
    }
    private static ImportModels.Entry view(ImportEntry entry) {
        return new ImportModels.Entry(entry.getSpec().number(), entry.getState().name(), entry.getQsoId(),
            entry.getError(), entry.getAttemptedAt(), ImportModels.Mapping.from(entry.getSpec().mapping()),
            entry.getMetadata().getVersion(), entry.decisionPending(), entry.getSourceIdentity());
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
