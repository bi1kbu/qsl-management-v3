package com.bi1kbu.qsl.eqsl.mailtemplate;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateJson;
import com.bi1kbu.qsl.qso.QsoService;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class EqslMailTemplateService {
    private static final Sort ORDER = Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"));
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final EqslOperations operations;
    private final AuditWriter audit;
    private final QsoService qsos;

    public EqslMailTemplateService(ReactiveExtensionClient client, CallsignService callsigns,
                                  EqslOperations operations, AuditWriter audit, QsoService qsos) {
        this.client = client; this.callsigns = callsigns; this.operations = operations; this.audit = audit; this.qsos = qsos;
    }

    public Mono<EqslMailTemplateModels.View> create(Actor actor, String scope, EqslMailTemplateModels.Create input) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03).flatMap(instance -> {
            if (input == null) { throw InputText.invalid("须提供邮件模板"); }
            var command = command(input.name(), input.enabled(), input.subject(), input.body());
            String id = RequestIdentity.name("eqsl-mail-template", scope + ":" + actor.username(), input.requestId());
            String digest = RequestIdentity.digest(command.name(), Boolean.toString(command.enabled()), command.subject(), command.body());
            return client.fetch(EqslMailTemplate.class, id).flatMap(existing -> {
                if (!scope.equals(existing.getSpec().callsignId()) || !actor.username().equals(existing.getSpec().createdBy())
                    || !digest.equals(existing.getCreationDigest())) {
                    return Mono.error(conflict("此请求编号已用于其他邮件模板内容，请重新发起"));
                }
                return existing.getPendingAudit() != null && "CREATE".equals(existing.getPendingAudit().action())
                    ? savePendingAudit(existing) : Mono.just(existing);
            }).switchIfEmpty(Mono.defer(() -> {
                Instant now = Instant.now();
                var template = new EqslMailTemplate();
                template.setMetadata(RequestIdentity.metadata(id));
                template.setSpec(spec(scope, command, actor.username(), now, actor.username(), now));
                template.setBusinessRevision(UUID.randomUUID().toString());
                template.setCreationDigest(digest);
                template.setPendingAudit(new AuditEvent(id + ":create", now, actor.username(), scope,
                    "EqslMailTemplate", id, "CREATE", changes(null, template.getSpec())));
                return operations.write(client.create(template)).flatMap(this::savePendingAudit);
            })).map(EqslMailTemplateModels.View::from);
        }));
    }

    public Mono<EqslMailTemplateModels.View> update(Actor actor, String scope, String id, EqslMailTemplateModels.Update input) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03)
            .then(Mono.defer(() -> requireTemplate(scope, id))).flatMap(template -> {
                if (input == null || input.version() == null || input.version() < 0
                    || input.businessRevision() == null || input.businessRevision().isBlank()) {
                    throw InputText.invalid("须提供模板当前版本和业务修订标识");
                }
                if (template.getPendingAudit() != null) { throw conflict("邮件模板尚有审计待补记，请先补记"); }
                if (!input.version().equals(template.getMetadata().getVersion())
                    || !input.businessRevision().equals(template.getBusinessRevision())) {
                    throw conflict("邮件模板已改变，请重新读取后编辑");
                }
                var command = command(input.name(), input.enabled(), input.subject(), input.body());
                var before = template.getSpec();
                Instant now = Instant.now();
                var after = spec(scope, command, before.createdBy(), before.createdAt(), actor.username(), now);
                var changes = changes(before, after);
                if (changes.isEmpty()) { return Mono.just(template); }
                template.setSpec(after);
                template.setBusinessRevision(UUID.randomUUID().toString());
                template.setPendingAudit(new AuditEvent(id + ":update:" + UUID.randomUUID(), now, actor.username(), scope,
                    "EqslMailTemplate", id, "UPDATE", changes));
                return operations.write(client.update(template)).flatMap(this::savePendingAudit);
            }).map(EqslMailTemplateModels.View::from));
    }

    public Mono<EqslMailTemplateModels.View> get(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope)
            .then(Mono.defer(() -> requireTemplate(scope, id))).map(EqslMailTemplateModels.View::from));
    }

    public Mono<EqslMailTemplateModels.Templates> list(Actor actor, String scope, int page, int size, String keyword) {
        return operations.run(() -> callsigns.requireCardContinuation(actor, scope).flatMap(instance -> {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("页码须大于 0，每页条数须为 1–100"); }
            String query = InputText.optional(keyword, "搜索文字", 128);
            return client.listAll(EqslMailTemplate.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope)).build(), ORDER)
                .filter(template -> scope.equals(template.getSpec().callsignId()))
                .filter(template -> query == null || template.getSpec().name().toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT)))
                .collectList().map(all -> new EqslMailTemplateModels.Templates(all.stream()
                    .skip((long) (page - 1) * size).limit(size).map(EqslMailTemplateModels.View::from).toList(), page, size, all.size()));
        }));
    }

    public Mono<EqslMailTemplateModels.View> retryAudit(Actor actor, String scope, String id) {
        return operations.run(() -> callsigns.requireManagement(actor, scope, PermissionNode.P03)
            .then(Mono.defer(() -> requireTemplate(scope, id))).flatMap(this::savePendingAudit).map(EqslMailTemplateModels.View::from));
    }

    public Mono<EqslMailTemplateModels.Rendered> preview(Actor actor, String scope, EqslMailTemplateModels.Preview input) {
        return operations.run(() -> callsigns.requireOperation(actor, scope, PermissionNode.P03).flatMap(instance -> {
            if (input == null) { throw InputText.invalid("须提供邮件预览内容"); }
            EqslMailTemplateText.validate(input.subject(), input.body());
            return qsos.get(actor, scope, InputText.required(input.qsoId(), "通联编号", 128)).map(qso -> {
                if (qso.deleted()) { throw conflict("已软删除的通联不能用于邮件预览"); }
                return EqslMailTemplateText.render(input.subject(), input.body(), qso);
            });
        }));
    }

    public Mono<EqslMailTemplateModels.Draft> validateJson(Actor actor, String scope, String text) {
        return callsigns.requireManagement(actor, scope, PermissionNode.P03).map(instance -> {
            var input = EqslTemplateJson.read(text, EqslMailTemplateModels.Draft.class);
            if (input.enabled() == null || input.subject() == null || input.body() == null) {
                throw InputText.invalid("须提供 enabled、subject 和 body 字段，标题和正文可用空字符串");
            }
            EqslMailTemplateText.validateDraft(input.subject(), input.body());
            return new EqslMailTemplateModels.Draft(EqslTemplateJson.name(input.name()), input.enabled(),
                input.subject(), input.body());
        });
    }

    /** Caller holds EqslOperations while fixing a send plan; this read must not reacquire its queue. */
    public Mono<EqslMailTemplate.Snapshot> snapshot(Actor actor, String scope, String id) {
        return callsigns.requireOperation(actor, scope, PermissionNode.P03).then(Mono.defer(() -> enabledSnapshot(scope, id)));
    }

    /** Existing cards may continue after an instance is blocked; template editing remains restricted. */
    public Mono<EqslMailTemplate.Snapshot> snapshotForContinuation(Actor actor, String scope, String id) {
        return callsigns.requireCardContinuation(actor, scope).then(Mono.defer(() -> enabledSnapshot(scope, id)));
    }

    private Mono<EqslMailTemplate.Snapshot> enabledSnapshot(String scope, String id) {
        return requireTemplate(scope, id).map(template -> {
                var spec = template.getSpec();
                if (!spec.enabled() || template.getPendingAudit() != null) { throw conflict("邮件模板已停用或有审计待补记，不能用于发卡"); }
                EqslMailTemplateText.validate(spec.subject(), spec.body());
                return new EqslMailTemplate.Snapshot(id, template.getBusinessRevision(), spec.name(), spec.subject(), spec.body());
            });
    }

    public EqslMailTemplateModels.Rendered render(EqslMailTemplate.Snapshot snapshot, ApiModels.QsoView qso) {
        return EqslMailTemplateText.render(snapshot.subject(), snapshot.body(), qso);
    }

    private Mono<EqslMailTemplate> requireTemplate(String scope, String id) {
        return client.fetch(EqslMailTemplate.class, id).filter(template -> scope.equals(template.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "当前实例中不存在此邮件模板")));
    }

    private Mono<EqslMailTemplate> savePendingAudit(EqslMailTemplate template) {
        if (template.getPendingAudit() == null) { return Mono.just(template); }
        return audit.append(template.getPendingAudit()).then(Mono.defer(() -> {
            template.setPendingAudit(null);
            return operations.write(client.update(template));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "邮件模板已保存，审计追加或确认失败；请打开原记录补记，勿重新新增", error));
    }

    private static Command command(String name, Boolean enabled, String subject, String body) {
        if (enabled == null) { throw InputText.invalid("须明确是否启用模板"); }
        EqslMailTemplateText.validate(subject, body);
        return new Command(InputText.required(name, "模板名称", 128), enabled, subject, body == null ? "" : body);
    }
    private static EqslMailTemplate.Spec spec(String scope, Command command, String creator, Instant createdAt, String updater, Instant updatedAt) {
        return new EqslMailTemplate.Spec(scope, command.name(), command.enabled(), command.subject(), command.body(), creator, createdAt, updater, updatedAt);
    }
    private static List<AuditEvent.Change> changes(EqslMailTemplate.Spec before, EqslMailTemplate.Spec after) {
        var changes = new ArrayList<AuditEvent.Change>();
        change(changes, "name", before == null ? null : before.name(), after.name());
        change(changes, "enabled", before == null ? null : Boolean.toString(before.enabled()), Boolean.toString(after.enabled()));
        change(changes, "subject", before == null ? null : before.subject(), after.subject());
        change(changes, "body", before == null ? null : before.body(), after.body());
        return changes;
    }
    private static void change(List<AuditEvent.Change> changes, String field, String before, String after) {
        if (!Objects.equals(before, after)) { changes.add(new AuditEvent.Change(field, before, after)); }
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private record Command(String name, boolean enabled, String subject, String body) { }
}
