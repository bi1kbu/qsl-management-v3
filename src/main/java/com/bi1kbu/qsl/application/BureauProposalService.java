package com.bi1kbu.qsl.application;

import static com.bi1kbu.qsl.reference.ReferenceAudit.conflict;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.application.BureauProposalModels.Details;
import com.bi1kbu.qsl.application.BureauProposalModels.Status;
import com.bi1kbu.qsl.application.BureauProposalModels.View;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.reference.Bureau;
import com.bi1kbu.qsl.reference.BureauModels;
import com.bi1kbu.qsl.reference.BureauService;
import com.bi1kbu.qsl.reference.ReferenceAudit;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.List;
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
import tools.jackson.databind.json.JsonMapper;

@Component
public class BureauProposalService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final AccessControl access;
    private final AuditWriter audit;
    private final BureauService bureaus;

    public BureauProposalService(ReactiveExtensionClient client, ReferenceOperations operations,
                                  AccessControl access, AuditWriter audit, BureauService bureaus) {
        this.client = client;
        this.operations = operations;
        this.access = access;
        this.audit = audit;
        this.bureaus = bureaus;
    }

    /** Called only after the application service has validated its public submission scope. */
    public Mono<Status> submit(String callsignId, String applicationId, Details input, Instant submittedAt) {
        return submit(callsignId, applicationId, null, input, submittedAt);
    }

    /** Each correction is a distinct proposal; earlier approval or rejection remains history. */
    public Mono<Status> submit(String callsignId, String applicationId, String correctionId,
                               Details input, Instant submittedAt) {
        return operations.run(() -> {
            String instance = InputText.required(callsignId, "实例编号", 253);
            String application = InputText.required(applicationId, "申请编号", 253);
            var details = Details.validate(input);
            if (submittedAt == null) { throw InputText.invalid("须提供申请提交UTC时间"); }
            String id = correctionId == null ? BureauProposal.idFor(application)
                : BureauProposal.idFor(application, correctionId);
            String digest = RequestIdentity.digest(instance, application, JSON.writeValueAsString(details),
                submittedAt.toString());
            return client.fetch(BureauProposal.class, id).flatMap(existing -> {
                if (!digest.equals(existing.getSpec().submissionDigest())) {
                    return Mono.error(conflict("此申请已提交其他卡片局资料，不能覆盖原始提交"));
                }
                return finishAudit(existing);
            }).switchIfEmpty(Mono.defer(() -> {
                var value = new BureauProposal();
                value.setMetadata(RequestIdentity.metadata(id));
                value.setSpec(new BureauProposal.Spec(instance, application, details, submittedAt, digest));
                return save(value, true, "anonymous", submittedAt, "SUBMIT", "submit",
                    List.of(new AuditEvent.Change("details", null, JSON.writeValueAsString(details))));
            })).map(Status::from);
        });
    }

    /** Internal application boundary; callers must verify the returned application and instance. */
    public Mono<Status> readStatus(String id) {
        return fetch(id).map(Status::from);
    }

    public Mono<BureauProposalModels.Page> list(Actor actor, int page, int size, boolean includeReviewed) {
        return operations.run(() -> manager(actor).flatMap(current -> {
            if (page < 1 || size < 1 || size > 100) { throw InputText.invalid("每页条数须为1–100，页码须大于0"); }
            var options = ListOptions.builder();
            if (!includeReviewed) {
                options.andQuery(run.halo.app.extension.index.query.Queries.or(
                    run.halo.app.extension.index.query.Queries.in("state", List.of("PENDING", "APPROVING_NEW")),
                    run.halo.app.extension.index.query.Queries.equal("auditPending", "true")));
            }
            return client.listBy(BureauProposal.class, options.build(),
                PageRequestImpl.of(page, size, Sort.by(Sort.Order.desc("spec.submittedAt"),
                    Sort.Order.asc("metadata.name"))))
                .map(result -> new BureauProposalModels.Page(result.getItems().stream().map(View::from).toList(),
                    page, size, result.getTotal()));
        }));
    }

    public Mono<View> get(Actor actor, String id) {
        return operations.run(() -> manager(actor).then(fetch(id)).map(View::from));
    }

    public Mono<View> approveNew(Actor actor, String id, BureauProposalModels.ApproveNew input) {
        // Leave the shared-reference queue before calling BureauService, which uses the same queue.
        return operations.run(() -> manager(actor).flatMap(current -> fetch(id).flatMap(value -> {
            if (input == null) { throw InputText.invalid("须提供卡片局核对资料"); }
            pending(value, input.version());
            var corrected = Details.validate(input.details());
            return accountCreatedAt(current.username()).flatMap(identity -> {
                String requestId = UUID.randomUUID().toString();
                String target = RequestIdentity.name("bureau", current.username(), requestId);
                Instant now = Instant.now();
                value.setCreation(new BureauProposal.Creation(requestId, current.username(), identity,
                    corrected, target, now));
                value.setState(BureauProposal.State.APPROVING_NEW);
                return save(value, false, current.username(), now, "APPROVE_NEW_STARTED", "prepare",
                    List.of(new AuditEvent.Change("approvedDetails", null, JSON.writeValueAsString(corrected)),
                        new AuditEvent.Change("bureauId", null, target)));
            });
        }))).flatMap(value -> resume(actor, value.getMetadata().getName()));
    }

    public Mono<View> approveExisting(Actor actor, String id, BureauProposalModels.ApproveExisting input) {
        return operations.run(() -> manager(actor).flatMap(current -> fetch(id).flatMap(value -> {
            if (input == null) { throw InputText.invalid("须明确选择正式卡片局"); }
            pending(value, input.version());
            return selectable(input.bureauId()).flatMap(bureau -> approve(value, bureau.getMetadata().getName(),
                current.username(), Instant.now(), "APPROVE_EXISTING"));
        })).map(View::from));
    }

    public Mono<View> reject(Actor actor, String id, BureauProposalModels.Reject input) {
        return operations.run(() -> manager(actor).flatMap(current -> fetch(id).flatMap(value -> {
            if (input == null) { throw InputText.invalid("须提供拒绝原因"); }
            pending(value, input.version());
            String reason = InputText.required(input.reason(), "拒绝原因", 2000);
            Instant now = Instant.now();
            value.setDecision(new BureauProposal.Decision(current.username(), now, reason));
            value.setState(BureauProposal.State.REJECTED);
            return save(value, false, current.username(), now, "REJECT", "reject",
                List.of(new AuditEvent.Change("state", "PENDING", "REJECTED"),
                    new AuditEvent.Change("reason", null, reason)));
        })).map(View::from));
    }

    public Mono<View> resume(Actor actor, String id) {
        return operations.run(() -> manager(actor).then(fetch(id)).flatMap(this::finishAudit))
            .flatMap(value -> {
                if (value.getState() == BureauProposal.State.APPROVED) { return Mono.just(View.from(value)); }
                if (value.getState() != BureauProposal.State.APPROVING_NEW) {
                    return Mono.error(conflict("此候选没有待继续的新建审批"));
                }
                var command = value.getCreation();
                return originalCreator(command).flatMap(original -> bureaus.create(original, bureauInput(command)))
                    .then(operations.run(() -> manager(actor).then(fetch(id)).flatMap(current -> {
                        if (current.getState() == BureauProposal.State.APPROVED) { return finishAudit(current); }
                        if (current.getState() != BureauProposal.State.APPROVING_NEW
                            || !command.equals(current.getCreation())) {
                            return Mono.error(conflict("候选审批决定已变化，请重新读取"));
                        }
                        return selectable(command.bureauId()).flatMap(bureau -> approve(current,
                            bureau.getMetadata().getName(), command.actor(), command.decidedAt(), "APPROVE_NEW"));
                    })).map(View::from));
            });
    }

    public Mono<View> retryAudit(Actor actor, String id) {
        return operations.run(() -> manager(actor).then(fetch(id)).flatMap(this::finishAudit).map(View::from));
    }

    private Mono<BureauProposal> approve(BureauProposal value, String bureauId, String actor,
                                          Instant at, String action) {
        String previous = value.getState().name();
        value.setState(BureauProposal.State.APPROVED);
        value.setBureauId(bureauId);
        value.setDecision(new BureauProposal.Decision(actor, at, null));
        return save(value, false, actor, at, action, "approve",
            List.of(new AuditEvent.Change("state", previous, "APPROVED"),
                new AuditEvent.Change("bureauId", null, bureauId)));
    }

    private Mono<Actor> manager(Actor actor) {
        return access.actorFor(actor.username()).filter(Actor::callsignAdmin)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                "卡片局候选审核需要呼号管理员及以上权限")));
    }

    private Mono<Instant> accountCreatedAt(String username) {
        return client.fetch(User.class, username)
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null && user.getSpec() != null
                && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .flatMap(user -> Mono.justOrEmpty(user.getMetadata().getCreationTimestamp()))
            .switchIfEmpty(Mono.error(conflict("原审批账号不可用或缺少账号创建身份")));
    }

    private Mono<Actor> originalCreator(BureauProposal.Creation command) {
        return accountCreatedAt(command.actor()).flatMap(identity -> {
            if (!identity.equals(command.accountCreatedAt())) {
                return Mono.error(conflict("原审批账号身份已变化，不能由同名账号继续新建正式局"));
            }
            return access.actorFor(command.actor()).filter(Actor::callsignAdmin)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "原审批账号已无正式局维护权限，请恢复原账号权限后继续")));
        });
    }

    private Mono<Bureau> selectable(String id) {
        return client.fetch(Bureau.class, InputText.required(id, "正式卡片局编号", 253))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "正式卡片局不存在")))
            .map(value -> {
                if (!value.getSpec().enabled() || value.getSpec().deleted() || value.getPendingAudit() != null) {
                    throw conflict("正式卡片局须启用、未删除且审计完整");
                }
                return value;
            });
    }

    private Mono<BureauProposal> fetch(String id) {
        return client.fetch(BureauProposal.class, InputText.required(id, "卡片局候选编号", 253))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "卡片局候选不存在")));
    }

    private static void pending(BureauProposal value, Long version) {
        ReferenceAudit.editable(version, value.getMetadata().getVersion(), value.getPendingAudit());
        if (value.getState() != BureauProposal.State.PENDING) {
            throw conflict("此候选已有审核决定，不能更换决定；未完成的新建审批请继续原操作");
        }
    }

    private Mono<BureauProposal> save(BureauProposal value, boolean create, String actor, Instant at,
                                      String action, String command, List<AuditEvent.Change> changes) {
        value.setPendingAudit(new AuditEvent(value.getMetadata().getName() + ":" + command, at,
            actor, value.getSpec().callsignId(), "BureauProposal", value.getMetadata().getName(), action, changes));
        return operations.write(create ? client.create(value) : client.update(value)).flatMap(this::finishAudit);
    }

    private Mono<BureauProposal> finishAudit(BureauProposal value) {
        if (value.getPendingAudit() == null) { return Mono.just(value); }
        return audit.append(value.getPendingAudit()).then(Mono.defer(() -> {
            value.setPendingAudit(null);
            return operations.write(client.update(value));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "卡片局候选已保存，审计尚未完成；请读取状态并补记，勿重新提交或更换审核决定", error));
    }

    private static BureauModels.Input bureauInput(BureauProposal.Creation command) {
        var d = command.details();
        return new BureauModels.Input(command.requestId(), null, d.name(), d.country(), d.recipient(),
            d.addressLine1(), d.addressLine2(), d.postalCode(), null, d.phone(), d.email(),
            d.instructions(), null, true);
    }

}
