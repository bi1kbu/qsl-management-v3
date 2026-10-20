package com.bi1kbu.qsl.qso;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.QsoInput;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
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

    public QsoService(ReactiveExtensionClient client, CallsignService callsigns,
                      AuditWriter audit, QsoOperations operations) {
        this.client = client;
        this.callsigns = callsigns;
        this.audit = audit;
        this.operations = operations;
    }

    public Mono<ApiModels.QsoView> create(Actor actor, String callsignId, ApiModels.CreateQso input) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance -> operations.run(() -> {
            var fields = QsoInput.validate(input);
            String id = RequestIdentity.name("qso", callsignId + ":" + actor.username(), input.requestId());
            String digest = QsoChanges.creationDigest(fields);
            return client.fetch(Qso.class, id)
                .flatMap(qso -> {
                    String original = qso.getCreationDigest() == null
                        ? QsoChanges.creationDigest(qso.getSpec().fields()) : qso.getCreationDigest();
                    if (!qso.getSpec().callsignId().equals(callsignId)
                        || !qso.getSpec().createdBy().equals(actor.username()) || !original.equals(digest)) {
                        return Mono.error(conflict("此请求编号已用于其他通联内容，请重新发起"));
                    }
                    // Replaying an old create never re-applies its fields to an edited record.
                    return qso.getPendingAudit() != null && "CREATE".equals(qso.getPendingAudit().action())
                        ? savePendingAudit(qso) : Mono.just(qso);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    Instant now = Instant.now();
                    var qso = new Qso();
                    qso.setMetadata(RequestIdentity.metadata(id));
                    qso.setSpec(new Qso.Spec(callsignId, instance.getSpec().defaultActivityId(),
                        fields, actor.username(), now, actor.username(), now));
                    qso.setCreationDigest(digest);
                    qso.setPendingAudit(event(qso, actor, now, "CREATE", "create",
                        QsoChanges.between(null, fields)));
                    return operations.write(client.create(qso)).flatMap(this::savePendingAudit);
                }))
                .map(ApiModels.QsoView::from);
        }));
    }

    public Mono<ApiModels.QsoView> get(Actor actor, String callsignId, String qsoId) {
        return callsigns.requireAccessible(actor, callsignId)
            .then(Mono.defer(() -> requireQso(callsignId, qsoId))).map(ApiModels.QsoView::from);
    }

    public Mono<ApiModels.QsoView> edit(Actor actor, String callsignId, String qsoId,
                                       ApiModels.EditQso input) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance -> operations.run(() ->
            requireQso(callsignId, qsoId).flatMap(qso -> {
                if (input.version() == null || input.version() < 0) {
                    return Mono.error(InputText.invalid("须提供当前通联记录版本"));
                }
                if (qso.getPendingAudit() != null) {
                    return Mono.error(conflict("通联记录尚有审计待补记，请先补记后再编辑"));
                }
                if (!input.version().equals(qso.getMetadata().getVersion())) {
                    return Mono.error(conflict("通联记录已被修改，请重新读取后操作"));
                }
                var fields = QsoInput.validate(input);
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
                qso.setSpec(new Qso.Spec(spec.callsignId(), spec.activityId(), fields,
                    spec.createdBy(), spec.createdAt(), actor.username(), now));
                qso.setPendingAudit(event(qso, actor, now, "MANUAL_UPDATE", "edit:" + input.version(), changes));
                return operations.write(client.update(qso)).flatMap(this::savePendingAudit);
            }).map(ApiModels.QsoView::from)));
    }

    public Mono<ApiModels.QsoView> retryAudit(Actor actor, String callsignId, String qsoId) {
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance -> operations.run(() ->
            requireQso(callsignId, qsoId).flatMap(this::savePendingAudit).map(ApiModels.QsoView::from)));
    }

    public Mono<ApiModels.Qsos> list(Actor actor, String callsignId, int page, int size) {
        return page(actor, callsignId, page, size, false);
    }

    public Mono<ApiModels.Qsos> pending(Actor actor, String callsignId, int page, int size) {
        return page(actor, callsignId, page, size, true);
    }

    private Mono<ApiModels.Qsos> page(Actor actor, String callsignId, int page, int size, boolean pendingOnly) {
        if (page < 1 || size < 1 || size > 100) {
            return Mono.error(InputText.invalid("页码须大于 0，每页条数须为 1–100"));
        }
        return callsigns.requireAccessible(actor, callsignId).flatMap(instance -> operations.run(() -> {
            var options = ListOptions.builder().andQuery(equal("spec.callsignId", callsignId));
            if (pendingOnly) {
                options.andQuery(equal("auditPending", "true"));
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
