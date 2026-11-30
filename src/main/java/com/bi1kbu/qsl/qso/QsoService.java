package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.or;
import static run.halo.app.extension.index.query.Queries.startsWith;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.Activity;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.index.query.Condition;

@Component
public class QsoService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final AuditWriter audit;
    private final QsoOperations operations;
    private final QsoReferences references;
    private final ActivityService activities;

    public QsoService(ReactiveExtensionClient client, CallsignService callsigns,
                      AuditWriter audit, QsoOperations operations, QsoReferences references,
                      ActivityService activities) {
        this.client = client;
        this.callsigns = callsigns;
        this.audit = audit;
        this.operations = operations;
        this.references = references;
        this.activities = activities;
    }

    public Mono<ApiModels.QsoView> create(Actor actor, String callsignId, ApiModels.CreateQso input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance -> {
            var preset = QsoEntryPreset.from(input);
            var fields = QsoInput.parseNewEntry(input);
            String id = RequestIdentity.name("qso", callsignId + ":" + actor.username(), input.requestId());
            String selection = InputText.optional(input.activityId(), "活动ID", 100);
            String activityId = selection == null ? instance.getSpec().defaultActivityId() : selection;
            String creationDigest = preset == null ? QsoChanges.creationDigest(fields, activityId)
                : preset.creationDigest(fields, activityId);
            return client.fetch(Qso.class, id)
                .flatMap(qso -> {
                    if (!qso.getSpec().callsignId().equals(callsignId)
                        || !qso.getSpec().createdBy().equals(actor.username())
                        || !(preset == null ? QsoChanges.matchesCreation(qso, fields, activityId)
                            : creationDigest.equals(qso.getCreationDigest()))) {
                        return Mono.error(conflict("此请求编号已用于其他通联内容，请重新发起"));
                    }
                    if (qso.getDeleted()) {
                        return requireDeletedAccess(actor, callsignId).thenReturn(qso);
                    }
                    // Replaying an old create never re-applies its fields to an edited record.
                    Mono<Qso> recorded = qso.getPendingAudit() != null && "CREATE".equals(qso.getPendingAudit().action())
                        ? savePendingAudit(qso) : Mono.just(qso);
                    // A replay may finish its own original contribution, never a later edit's work.
                    return recorded.flatMap(current -> current.getPendingReference() != null
                        && (id + ":create").equals(current.getPendingReference().id())
                        ? saveReference(current) : Mono.just(current));
                })
                .switchIfEmpty(Mono.defer(() -> activities.useForQso(actor, callsignId, activityId, activity -> {
                    if (fields.freq() == null) { throw InputText.invalid("通联录入须填写频率（MHz）"); }
                    var base = fields.stationCallsign() == null
                        ? fields.withStationCallsign(stationCallsign(instance, activity)) : fields;
                    var prepared = prepareEntry(activity, base.withDerivedBands(), preset);
                    QsoInput.requireFrequencyConfirmation(prepared.fields(), input.confirmFrequencyConflict());
                    Instant now = Instant.now();
                    var resolved = references.withSubject(prepared.fields().withDerivedBands());
                    return references.prepare(null, resolved, id + ":create", actor.username(), now).flatMap(plan -> {
                        var qso = new Qso();
                        qso.setMetadata(RequestIdentity.metadata(id));
                        qso.setSpec(new Qso.Spec(callsignId, activityId,
                            resolved, actor.username(), now, actor.username(), now));
                        qso.setActivityName(activity.getSpec().name());
                        QsoChanges.revise(qso);
                        qso.setCreationDigest(creationDigest);
                        var changes = new java.util.ArrayList<>(QsoChanges.between(null, resolved));
                        if (!prepared.retained().isEmpty()) {
                            qso.setRetainedValues(prepared.retained());
                            prepared.retained().forEach(value -> changes.add(new AuditEvent.Change(
                                "ADIF." + value.name(), null, value.field().value())));
                        }
                        changes.add(new AuditEvent.Change("activityId", null, activityId));
                        changes.add(new AuditEvent.Change("activityName", null, activity.getSpec().name()));
                        qso.setPendingAudit(event(qso, actor, now, "CREATE", "create",
                            changes));
                        references.attach(qso, plan);
                        return operations.write(client.create(qso)).flatMap(this::savePendingAudit)
                            .flatMap(this::saveReference);
                    });
                })))
                .map(ApiModels.QsoView::from);
        }));
    }

    private static String stationCallsign(CallsignInstance instance, Activity activity) {
        String base = instance.getSpec().callsign();
        String suffix = activity.details().callsignSuffix();
        return suffix == null ? base : base + "/" + suffix.replaceFirst("^/+", "");
    }

    private static QsoEntryPreset.Prepared prepareEntry(Activity activity, QsoFields fields, QsoEntryPreset submitted) {
        var mode = activity.effectiveMode();
        if (submitted != null && submitted.mode() != mode) {
            throw InputText.invalid("提交的活动预设字段与活动类型不一致");
        }
        if ((submitted == null && mode == Activity.Mode.CONTEST)
            || (submitted != null && !submitted.activityVersion().equals(activity.getMetadata().getVersion()))) {
            throw conflict("活动配置已变更，请重新读取活动后再保存");
        }
        if (mode == Activity.Mode.CONTEST) {
            return submitted.prepare(fields, activity.details().contestPreset());
        }
        if (submitted != null) { return submitted.prepare(fields, activity.effectiveRegularPreset()); }
        if (activity.details().regularPreset() == null) { return new QsoEntryPreset.Prepared(fields, List.of()); }
        // Older clients can still submit typed regular fields, but cannot bypass the saved field rules.
        return new QsoEntryPreset(mode, null, Map.of()).prepare(fields, activity.effectiveRegularPreset());
    }

    /** Returns a stable duplicate key for complete call/date/minute facts, or null when unavailable. */
    public static String candidateKey(QsoFields fields) {
        if (fields == null || fields.stationCallsign() == null || fields.stationCallsign().isBlank()
            || fields.call() == null || fields.call().isBlank()
            || fields.qsoDate() == null || fields.timeOn() == null || fields.timeOn().length() < 5) {
            return null;
        }
        String station = fields.stationCallsign().trim().toUpperCase(Locale.ROOT);
        String call = fields.call().trim().toUpperCase(Locale.ROOT);
        if (station.isEmpty() || call.isEmpty()) { return null; }
        return RequestIdentity.digest(station, call, fields.qsoDate().toString(), fields.timeOn().substring(0, 5));
    }

    public Mono<ApiModels.QsoView> get(Actor actor, String callsignId, String qsoId) {
        return callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireReadableQso(actor, callsignId, qsoId))).map(ApiModels.QsoView::from);
    }

    public Mono<ApiModels.QsoView> edit(Actor actor, String callsignId, String qsoId,
                                       ApiModels.EditQso input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance ->
            requireQso(callsignId, qsoId).flatMap(qso -> {
                editable(qso, input.version());
                var validated = QsoInput.validateEdit(input, qso.getSpec().fields());
                QsoInput.requireIncompleteConfirmation(validated, input.confirmIncomplete());
                var fields = qso.getImportOrigin() == null ? references.withSubject(validated) : validated;
                var spec = qso.getSpec();
                var changes = new java.util.ArrayList<>(QsoChanges.between(spec.fields(), fields));
                if (changes.isEmpty()) {
                    return Mono.just(qso);
                }
                if (qso.getImportOrigin() != null) {
                    changes.add(new AuditEvent.Change("importBatchId", null, qso.getImportOrigin().batchId()));
                    changes.add(new AuditEvent.Change("importFileSha256", null,
                        qso.getImportOrigin().fileSha256()));
                }
                QsoInput.requireFrequencyConfirmation(fields, input.confirmFrequencyConflict());
                // M0.9 had no edit operation. Capture its original command before the first edit;
                // this does not invent a historical CREATE audit or change creation metadata.
                if (qso.getCreationDigest() == null) {
                    qso.setCreationDigest(QsoChanges.creationDigest(spec.fields()));
                }
                Instant now = Instant.now();
                QsoChanges.revise(qso);
                if (qso.getImportOrigin() != null) {
                    qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), fields,
                        spec.createdBy(), spec.createdAt(), actor.username(), now));
                    qso.setContactProfileId(null);
                    qso.setPendingAudit(event(qso, actor, now, "MANUAL_UPDATE", "edit:" + qso.getBusinessRevision(), changes));
                    return operations.write(client.update(qso)).flatMap(this::savePendingAudit);
                }
                return references.prepare(qso, fields, qsoId + ":edit:" + qso.getBusinessRevision(), actor.username(), now)
                    .flatMap(plan -> {
                        qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), fields,
                            spec.createdBy(), spec.createdAt(), actor.username(), now));
                        // Association is confirmed again by this saved contribution, never by a guessed old value.
                        qso.setContactProfileId(null);
                        qso.setPendingAudit(event(qso, actor, now, "MANUAL_UPDATE", "edit:" + qso.getBusinessRevision(), changes));
                        references.attach(qso, plan);
                        return operations.write(client.update(qso)).flatMap(this::savePendingAudit)
                            .flatMap(this::saveReference);
                    });
            }).map(ApiModels.QsoView::from)));
    }

    public Mono<ApiModels.QsoView> retryAudit(Actor actor, String callsignId, String qsoId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P02)
            .flatMap(instance ->
            requireReadableQso(actor, callsignId, qsoId).flatMap(this::savePendingAudit).map(ApiModels.QsoView::from)));
    }

    public Mono<ApiModels.Qsos> list(Actor actor, String callsignId, int page, int size) {
        return Mono.defer(() -> list(actor, callsignId, QsoQuery.page(page, size)));
    }

    public Mono<ApiModels.Qsos> list(Actor actor, String callsignId, QsoQuery query) {
        return listExcluding(actor, callsignId, query, Set.of());
    }

    public Mono<ApiModels.Qsos> listExcluding(Actor actor, String callsignId, QsoQuery query, Set<String> excludedIds) {
        return listing(actor, callsignId, query, false, excludedIds);
    }

    public Mono<ApiModels.Qsos> records(Actor actor, String callsignId, QsoQuery query) {
        return list(actor, callsignId, query).flatMap(page -> withActivityTags(callsignId, page));
    }

    public Mono<ApiModels.Qsos> deleted(Actor actor, String callsignId, QsoQuery query) {
        return listing(actor, callsignId, query, true, Set.of()).flatMap(page -> withActivityTags(callsignId, page));
    }

    private Mono<ApiModels.Qsos> withActivityTags(String callsignId, ApiModels.Qsos page) {
        var activityIds = page.items().stream().map(ApiModels.QsoView::activityId)
            .filter(Objects::nonNull).collect(Collectors.toSet());
        return activities.tagsForActivities(callsignId, activityIds)
            .map(tags -> new ApiModels.Qsos(page.items(), page.page(), page.size(), page.total(), tags));
    }

    public Mono<List<String>> callsignSuggestions(Actor actor, String callsignId, String input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance -> {
                String key = QsoQuery.key(InputText.optional(input, "呼号片段", 64));
                if (key == null) { return Mono.just(List.of()); }
                Condition exact = equal("call", key);
                Condition prefix = startsWith("call", key);
                return Flux.concat(
                        recentCalls(callsignId, exact).take(1),
                        recentCalls(callsignId, prefix, not(exact)),
                        recentCalls(callsignId, contains("call", key), not(prefix)))
                    .distinct(QsoQuery::key).take(8).collectList();
            }));
    }

    private Flux<String> recentCalls(String callsignId, Condition first, Condition... other) {
        var options = QsoQuery.scopeOptions(callsignId, false).andQuery(first);
        for (Condition condition : other) { options.andQuery(condition); }
        return Flux.defer(() -> client.listAll(Qso.class, options.build(), QsoQuery.sort()))
            .filter(qso -> callsignId.equals(qso.getSpec().callsignId()) && !qso.getDeleted())
            .mapNotNull(qso -> qso.getSpec().fields().call());
    }

    /** Returns contact subjects only, without disclosing their source QSOs. */
    public Mono<Set<String>> counterpartSubjects(Actor actor, String callsignId, String query) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            client.listAll(Qso.class, QsoQuery.scopeOptions(callsignId, false).build(), Sort.by("metadata.name"))
                .mapNotNull(QsoService::counterpartSubject)
                .filter(subject -> query == null || subject.contains(query))
                .collect(java.util.stream.Collectors.toSet())));
    }

    public Mono<Boolean> hasCounterpartSubject(Actor actor, String callsignId, String subject) {
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
            client.listAll(Qso.class, QsoQuery.scopeOptions(callsignId, false)
                    .andQuery(contains("call", subject)).build(), Sort.by("metadata.name"))
                .any(qso -> callsignId.equals(qso.getSpec().callsignId()) && !qso.getDeleted()
                    && subject.equals(counterpartSubject(qso)))));
    }

    private static String counterpartSubject(Qso qso) {
        var fields = qso.getSpec().fields();
        return fields.callSubject() != null ? fields.callSubject() : CallsignSubject.suggestion(fields.call());
    }

    public Mono<ApiModels.QsoView> changeActivity(Actor actor, String callsignId, String qsoId,
                                                 QsoCommands.ChangeActivity input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> requireQso(callsignId, qsoId))).flatMap(qso -> {
                editable(qso, input.version());
                String activityId = InputText.required(input.activityId(), "活动ID", 100);
                return activities.useForQso(actor, callsignId, activityId, activity -> {
                    var spec = qso.getSpec();
                    if (spec.activityId().equals(activityId)) { return Mono.just(qso); }
                    // Old saved commands hashed only fields. Freeze their original activity before moving.
                    String digest = qso.getCreationDigest();
                    if (digest == null || !digest.startsWith("activity-v1:")) {
                        qso.setCreationDigest("activity-v1:" + RequestIdentity.digest(spec.activityId(),
                            digest == null ? QsoChanges.creationDigest(spec.fields()) : digest));
                    }
                    Instant now = Instant.now();
                    var changes = new java.util.ArrayList<AuditEvent.Change>();
                    changes.add(new AuditEvent.Change("activityId", spec.activityId(), activityId));
                    if (!java.util.Objects.equals(qso.getActivityName(), activity.getSpec().name())) {
                        changes.add(new AuditEvent.Change("activityName", qso.getActivityName(), activity.getSpec().name()));
                    }
                    qso.setSpec(new Qso.Spec(spec.callsignId(), activityId, spec.fields(), spec.createdBy(),
                        spec.createdAt(), actor.username(), now));
                    qso.setActivityName(activity.getSpec().name());
                    QsoChanges.revise(qso);
                    qso.setPendingAudit(event(qso, actor, now, "CHANGE_ACTIVITY", "activity:" + qso.getBusinessRevision(), changes));
                    return operations.write(client.update(qso)).flatMap(this::savePendingAudit);
                });
            }).map(ApiModels.QsoView::from));
    }

    public Mono<ApiModels.QsoView> softDelete(Actor actor, String callsignId, String qsoId,
                                             QsoCommands.Delete input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> requireQso(callsignId, qsoId))).flatMap(qso -> {
                editable(qso, input.version());
                Instant now = Instant.now();
                var spec = qso.getSpec();
                qso.setDeleted(true);
                QsoChanges.revise(qso);
                qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), spec.fields(), spec.createdBy(),
                    spec.createdAt(), actor.username(), now));
                qso.setPendingAudit(event(qso, actor, now, "SOFT_DELETE", "delete:" + qso.getBusinessRevision(),
                    List.of(new AuditEvent.Change("deleted", "false", "true"))));
                return operations.write(client.update(qso)).flatMap(this::savePendingAudit);
            }).map(ApiModels.QsoView::from));
    }

    public Mono<ApiModels.QsoView> allowCard(Actor actor, String callsignId, String qsoId,
                                            QsoCommands.AllowCard input) {
        return operations.run(() -> callsigns.requireManagement(actor, callsignId, PermissionNode.P03)
            .then(Mono.defer(() -> requireQso(callsignId, qsoId))).flatMap(qso -> {
                if (input == null) { throw InputText.invalid("须提供当前通联记录版本"); }
                // Complete only this business action's saved audit; no general P02 audit permission is granted.
                if (qso.cardSuppressionPending()) { return savePendingAudit(qso); }
                editable(qso, input.version());
                if (!qso.getCardSuppressed()) { return Mono.just(qso); }
                Instant now = Instant.now();
                var spec = qso.getSpec();
                qso.setCardSuppressed(false);
                QsoChanges.revise(qso);
                qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), spec.fields(), spec.createdBy(),
                    spec.createdAt(), actor.username(), now));
                qso.setPendingAudit(event(qso, actor, now, "ALLOW_CARD", "allow-card:" + qso.getBusinessRevision(),
                    List.of(new AuditEvent.Change("cardSuppressed", "true", "false"))));
                return operations.write(client.update(qso)).flatMap(this::savePendingAudit);
            }).map(ApiModels.QsoView::from));
    }

    public Mono<ApiModels.QsoView> resumeReference(Actor actor, String callsignId, String qsoId) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> requireReadableQso(actor, callsignId, qsoId)))
            .flatMap(this::savePendingAudit).flatMap(this::saveReference).map(ApiModels.QsoView::from));
    }

    public Mono<ApiModels.Qsos> pending(Actor actor, String callsignId, int page, int size) {
        return Mono.defer(() -> {
            QsoQuery.page(page, size);
            return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance ->
                callsigns.permissions(actor, instance).flatMap(permissions -> {
                    var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId))
                        .andQuery(or(equal("auditPending", "true"), equal("referencePending", "true")));
                    if (!canReadDeleted(instance, permissions)) { options.andQuery(equal("deleted", "false")); }
                    return client.listBy(Qso.class, options.build(), PageRequestImpl.of(page, size, QsoQuery.sort()))
                        .map(result -> new ApiModels.Qsos(result.getItems().stream()
                            .map(ApiModels.QsoView::from).toList(), page, size, result.getTotal()));
                })));
        });
    }

    private Mono<ApiModels.Qsos> listing(Actor actor, String callsignId, QsoQuery query, boolean deleted, Set<String> excludedIds) {
        return readRecords(actor, callsignId, deleted, () ->
            client.listBy(Qso.class, query.options(callsignId, deleted, excludedIds),
                    PageRequestImpl.of(query.page(), query.size(), query.order()))
                .map(result -> new ApiModels.Qsos(result.getItems().stream()
                    .map(ApiModels.QsoView::from).toList(), query.page(), query.size(), result.getTotal())));
    }

    <T> Mono<T> readRecords(Actor actor, String callsignId, boolean deleted, Supplier<Mono<T>> read) {
        return operations.run(() -> (deleted ? requireDeletedAccess(actor, callsignId)
            : callsigns.requireAccessible(actor, callsignId)).flatMap(instance -> read.get()));
    }

    private Mono<CallsignInstance> requireDeletedAccess(Actor actor, String callsignId) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance -> callsigns.permissions(actor, instance)
            .flatMap(permissions -> canReadDeleted(instance, permissions) ? Mono.just(instance)
                : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "查看已软删除通联须有P02管理权限"))));
    }

    private static boolean canReadDeleted(CallsignInstance instance, ApiModels.InstancePermissions permissions) {
        // Blocked instances remain readable only by the current superuser; business writes stay disabled.
        return permissions.p02Manage() || (instance.getSpec().blocked() && permissions.readAudit());
    }

    private Mono<Qso> requireReadableQso(Actor actor, String callsignId, String qsoId) {
        return requireQso(callsignId, qsoId).flatMap(qso -> qso.getDeleted()
            ? requireDeletedAccess(actor, callsignId).thenReturn(qso) : Mono.just(qso));
    }

    private static void editable(Qso qso, Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前通联记录版本"); }
        if (qso.getDeleted()) { throw conflict("通联记录已软删除，不能再编辑或调整活动"); }
        if (qso.getPendingAudit() != null) { throw conflict("通联记录尚有审计待补记，请先补记后再操作"); }
        if (qso.getPendingReference() != null) { throw conflict("共享资料补充未完成，请先继续补充后再操作"); }
        if (!version.equals(qso.getMetadata().getVersion())) { throw conflict("通联记录已被修改，请重新读取后操作"); }
    }

    private Mono<Qso> requireQso(String callsignId, String qsoId) {
        return client.fetch(Qso.class, qsoId).filter(qso -> qso.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "本实例中不存在此通联记录")));
    }

    private Mono<Qso> savePendingAudit(Qso qso) {
        if (qso.getPendingAudit() == null) {
            return Mono.just(qso);
        }
        return audit.append(qso.getPendingAudit()).then(Mono.defer(() -> {
            qso.setPendingAudit(null);
            return operations.write(client.update(qso));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "通联业务已保存，审计追加或确认失败；请查询当前记录并补记，勿重新新增", error));
    }

    private Mono<Qso> saveReference(Qso qso) {
        if (qso.getPendingReference() == null) { return Mono.just(qso); }
        return references.complete(qso).flatMap(value -> operations.write(client.update(value)))
            .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "通联已保存，共享资料补充或完成确认未完成；请打开通联记录继续补充，勿重复新增", error));
    }

    private static AuditEvent event(Qso qso, Actor actor, Instant now, String action, String suffix,
                                    List<AuditEvent.Change> changes) {
        String id = qso.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, now, actor.username(), qso.getSpec().callsignId(),
            "Qso", id, action, changes);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
