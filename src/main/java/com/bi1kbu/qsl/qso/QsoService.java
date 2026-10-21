package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.ActivityService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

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
            var fields = QsoInput.validate(input);
            String id = RequestIdentity.name("qso", callsignId + ":" + actor.username(), input.requestId());
            String selection = InputText.optional(input.activityId(), "活动ID", 100);
            String activityId = selection == null ? instance.getSpec().defaultActivityId() : selection;
            return client.fetch(Qso.class, id)
                .flatMap(qso -> {
                    if (!qso.getSpec().callsignId().equals(callsignId)
                        || !qso.getSpec().createdBy().equals(actor.username())
                        || !QsoChanges.matchesCreation(qso, fields, activityId)) {
                        return Mono.error(conflict("此请求编号已用于其他通联内容，请重新发起"));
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
                    Instant now = Instant.now();
                    var resolved = references.withSubject(fields);
                    return references.prepare(null, resolved, id + ":create", actor.username(), now).flatMap(plan -> {
                        var qso = new Qso();
                        qso.setMetadata(RequestIdentity.metadata(id));
                        qso.setSpec(new Qso.Spec(callsignId, activityId,
                            resolved, actor.username(), now, actor.username(), now));
                        qso.setActivityName(activity.getSpec().name());
                        qso.setCreationDigest(QsoChanges.creationDigest(fields, activityId));
                        var changes = new java.util.ArrayList<>(QsoChanges.between(null, resolved));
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

    public Mono<ApiModels.QsoView> get(Actor actor, String callsignId, String qsoId) {
        return callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireQso(callsignId, qsoId))).map(ApiModels.QsoView::from);
    }

    public Mono<ApiModels.QsoView> edit(Actor actor, String callsignId, String qsoId,
                                       ApiModels.EditQso input) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .flatMap(instance ->
            requireQso(callsignId, qsoId).flatMap(qso -> {
                if (input.version() == null || input.version() < 0) {
                    return Mono.error(InputText.invalid("须提供当前通联记录版本"));
                }
                if (qso.getPendingAudit() != null) {
                    return Mono.error(conflict("通联记录尚有审计待补记，请先补记后再编辑"));
                }
                if (qso.getPendingReference() != null) {
                    return Mono.error(conflict("共享资料补充未完成，请先继续补充后再编辑"));
                }
                if (!input.version().equals(qso.getMetadata().getVersion())) {
                    return Mono.error(conflict("通联记录已被修改，请重新读取后操作"));
                }
                var fields = references.withSubject(QsoInput.validate(input));
                var spec = qso.getSpec();
                var changes = QsoChanges.between(spec.fields(), fields);
                if (changes.isEmpty()) {
                    return Mono.just(qso);
                }
                // M0.9 had no edit operation. Capture its original command before the first edit;
                // this does not invent a historical CREATE audit or change creation metadata.
                if (qso.getCreationDigest() == null) {
                    qso.setCreationDigest(QsoChanges.creationDigest(spec.fields()));
                }
                Instant now = Instant.now();
                return references.prepare(qso, fields, qsoId + ":edit:" + input.version(), actor.username(), now)
                    .flatMap(plan -> {
                        qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), fields,
                            spec.createdBy(), spec.createdAt(), actor.username(), now));
                        // Association is confirmed again by this saved contribution, never by a guessed old value.
                        qso.setContactProfileId(null);
                        qso.setPendingAudit(event(qso, actor, now, "MANUAL_UPDATE", "edit:" + input.version(), changes));
                        references.attach(qso, plan);
                        return operations.write(client.update(qso)).flatMap(this::savePendingAudit)
                            .flatMap(this::saveReference);
                    });
            }).map(ApiModels.QsoView::from)));
    }

    public Mono<ApiModels.QsoView> retryAudit(Actor actor, String callsignId, String qsoId) {
        return operations.run(() -> callsigns.requireAuditRecovery(actor, callsignId, PermissionNode.P02)
            .flatMap(instance ->
            requireQso(callsignId, qsoId).flatMap(this::savePendingAudit).map(ApiModels.QsoView::from)));
    }

    public Mono<ApiModels.Qsos> list(Actor actor, String callsignId, int page, int size) {
        return page(actor, callsignId, page, size, false);
    }

    public Mono<ApiModels.QsoView> resumeReference(Actor actor, String callsignId, String qsoId) {
        return operations.run(() -> callsigns.requireOperation(actor, callsignId, PermissionNode.P02)
            .then(Mono.defer(() -> requireQso(callsignId, qsoId)))
            .flatMap(this::savePendingAudit).flatMap(this::saveReference).map(ApiModels.QsoView::from));
    }

    public Mono<ApiModels.Qsos> pending(Actor actor, String callsignId, int page, int size) {
        return page(actor, callsignId, page, size, true);
    }

    private Mono<ApiModels.Qsos> page(Actor actor, String callsignId, int page, int size, boolean pendingOnly) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        return operations.run(() -> callsigns.requireAccessible(actor, callsignId).flatMap(instance -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
            if (pendingOnly) {
                options.andQuery(or(equal("auditPending", "true"), equal("referencePending", "true")));
            }
            return client.listBy(Qso.class, options.build(), PageRequestImpl.of(page, size, Sort.by(
                    Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"))))
                .map(result -> new ApiModels.Qsos(result.getItems().stream()
                    .map(ApiModels.QsoView::from).toList(), page, size, result.getTotal()));
        }));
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
