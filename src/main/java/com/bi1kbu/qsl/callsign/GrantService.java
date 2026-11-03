package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class GrantService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CallsignOperations operations;
    private final AccessControl access;
    private final AuditWriter audit;

    public GrantService(ReactiveExtensionClient client, CallsignService callsigns,
                        CallsignOperations operations, AccessControl access, AuditWriter audit) {
        this.client = client;
        this.callsigns = callsigns;
        this.operations = operations;
        this.access = access;
        this.audit = audit;
    }

    public Mono<GrantModels.Target> target(Actor actor, String callsignId, String username) {
        return callsigns.requireGrantManager(actor, callsignId)
            .then(Mono.defer(() -> user(username)))
            .flatMap(user -> access.actorFor(user.getMetadata().getName())
                .map(target -> new GrantModels.Target(target.username(), user.getSpec().getDisplayName(),
                    target.operator() && !Boolean.TRUE.equals(user.getSpec().getDisabled()))));
    }

    public Mono<GrantModels.Grants> list(Actor actor, String callsignId, int page, int size) {
        if (page < 1 || size < 1 || size > 100) { return Mono.error(InputText.invalid("页码须大于0，每页条数须为1–100")); }
        return callsigns.requireGrantRead(actor, callsignId).then(Mono.defer(() ->
            client.listBy(CallsignGrant.class,
                ListOptions.builder().andQuery(equal("spec.callsignId", callsignId)).build(),
                PageRequestImpl.of(page, size, Sort.by(Sort.Order.asc("metadata.name"))))
                .flatMap(result -> Flux.fromIterable(result.getItems()).concatMap(this::view)
                    .collectList().map(items -> new GrantModels.Grants(items, page, size, result.getTotal())))));
    }

    public Mono<GrantModels.GrantView> create(Actor actor, String callsignId, GrantModels.Create input) {
        return operations.run(() -> callsigns.requireGrantManager(actor, callsignId).flatMap(instance -> {
            String username = InputText.required(input.username(), "用户名", 256);
            levels(input.p01(), input.p02(), input.p03());
            String request = RequestIdentity.name("grant-create", callsignId + ":" + actor.username(), input.requestId());
            String digest = RequestIdentity.digest(username, input.p01().name(), input.p02().name(), input.p03().name());
            String id = CallsignGrant.name(callsignId, username);
            return client.fetch(CallsignGrant.class, id).flatMap(grant -> {
                if (!request.equals(grant.getCreationRequest()) || !digest.equals(grant.getCreationDigest())) {
                    return Mono.error(conflict("此用户已有授权记录，请读取当前版本后调整或重新授权"));
                }
                // A create replay returns the current configuration; it never revives a revoked grant.
                return savePendingAudit(grant);
            }).switchIfEmpty(Mono.defer(() -> eligibleUser(username).flatMap(user -> access.roleRevision(username).flatMap(revision -> {
                Instant now = Instant.now();
                var grant = new CallsignGrant();
                grant.setMetadata(RequestIdentity.metadata(id));
                grant.setSpec(new CallsignGrant.Spec(callsignId, username, accountCreatedAt(user), revision, true,
                    input.p01(), input.p02(), input.p03(), actor.username(), now, actor.username(), now,
                    instance.getSpec().grantGeneration()));
                grant.setCreationRequest(request);
                grant.setCreationDigest(digest);
                grant.setPendingAudit(event(grant, actor.username(), now, "GRANT_CREATE", "create",
                    changes(null, grant.getSpec())));
                return operations.write(client.create(grant)).flatMap(this::savePendingAudit);
            })))).flatMap(this::view);
        }));
    }

    public Mono<GrantModels.GrantView> edit(Actor actor, String callsignId, String id, GrantModels.Edit input) {
        return operations.run(() -> callsigns.requireGrantManager(actor, callsignId)
            .flatMap(instance -> requireGrant(callsignId, id).flatMap(grant -> {
                matchVersion(grant, input.version());
                requireNoPending(grant);
                levels(input.p01(), input.p02(), input.p03());
                if (input.active() == null) { return Mono.error(InputText.invalid("须明确授权是否启用")); }
                Mono<AccountBinding> account = input.active() ? eligibleUser(grant.getSpec().username())
                    .flatMap(user -> access.roleRevision(grant.getSpec().username())
                        .map(revision -> new AccountBinding(accountCreatedAt(user), revision)))
                    : Mono.just(new AccountBinding(grant.getSpec().accountCreatedAt(), grant.getSpec().roleRevision()));
                return account.flatMap(binding -> {
                    var before = grant.getSpec();
                    Instant now = Instant.now();
                    var next = new CallsignGrant.Spec(callsignId, before.username(), binding.createdAt(), binding.roleRevision(), input.active(),
                        input.p01(), input.p02(), input.p03(), before.createdBy(), before.createdAt(), actor.username(), now,
                        input.active() ? instance.getSpec().grantGeneration() : before.grantGeneration());
                    var changes = changes(before, next);
                    if (changes.isEmpty()) { return Mono.just(grant); }
                    grant.setSpec(next);
                    grant.setPendingAudit(event(grant, actor.username(), now, "GRANT_ADJUST",
                        "edit:" + UUID.randomUUID(), changes));
                    return operations.write(client.update(grant)).flatMap(this::savePendingAudit);
                });
            }).flatMap(this::view)));
    }

    public Mono<GrantModels.GrantView> revoke(Actor actor, String callsignId, String id, GrantModels.Revoke input) {
        return operations.run(() -> callsigns.requireGrantManager(actor, callsignId)
            .then(Mono.defer(() -> requireGrant(callsignId, id))).flatMap(grant -> {
                requireVersion(input.version());
                if (!grant.getSpec().active()) { return savePendingAudit(grant); }
                matchVersion(grant, input.version());
                requireNoPending(grant);
                var before = grant.getSpec();
                Instant now = Instant.now();
                grant.setSpec(before.adjusted(false, before.p01(), before.p02(), before.p03(), actor.username(), now));
                grant.setPendingAudit(event(grant, actor.username(), now, "GRANT_REVOKE",
                    "revoke:" + UUID.randomUUID(), changes(before, grant.getSpec())));
                return operations.write(client.update(grant)).flatMap(this::savePendingAudit);
            }).flatMap(this::view));
    }

    public Mono<GrantModels.GrantView> retryAudit(Actor actor, String callsignId, String id) {
        return operations.run(() -> callsigns.requireGrantRead(actor, callsignId)
            .then(Mono.defer(() -> requireGrant(callsignId, id))).flatMap(this::savePendingAudit).flatMap(this::view));
    }

    private Mono<CallsignGrant> requireGrant(String callsignId, String id) {
        return client.fetch(CallsignGrant.class, id).filter(grant -> grant.getSpec().callsignId().equals(callsignId))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此授权")));
    }

    private Mono<User> user(String value) {
        String username = InputText.required(value, "用户名", 256);
        return client.fetch(User.class, username).filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getSpec() != null)
            .switchIfEmpty(Mono.error(InputText.invalid("用户不存在，请核对准确用户名")));
    }

    private Mono<User> eligibleUser(String username) {
        return user(username).flatMap(user -> access.actorFor(username).flatMap(target ->
            target.operator() && !Boolean.TRUE.equals(user.getSpec().getDisabled()) ? Mono.just(user)
                : Mono.error(InputText.invalid("共享对象须为当前有效的操作员或以上用户"))));
    }

    private Instant accountCreatedAt(User user) {
        var at = user.getMetadata().getCreationTimestamp();
        if (at == null) { throw conflict("用户缺少账号创建标识，无法安全绑定授权，请核对用户数据"); }
        return at;
    }

    private Mono<GrantModels.GrantView> view(CallsignGrant grant) {
        var spec = grant.getSpec();
        return client.fetch(User.class, spec.username()).flatMap(user -> access.actorFor(spec.username())
            .flatMap(target -> access.roleRevision(spec.username()).map(revision -> {
                String reason = !spec.active() ? "授权已撤销"
                    : !CallsignAccess.matchesAccount(grant, user) ? "目标账号已失效或账号身份已改变"
                    : !target.operator() ? "目标用户当前不具备操作员身份"
                    : !revision.equals(spec.roleRevision()) ? "Halo角色配置已调整，须重新授权" : null;
                return grantView(grant, user.getSpec() == null ? null : user.getSpec().getDisplayName(), reason);
            }))).switchIfEmpty(Mono.fromSupplier(() -> grantView(grant, null, "目标账号不存在")))
            .flatMap(value -> client.fetch(CallsignInstance.class, spec.callsignId())
                .map(instance -> instance.getSpec().grantGeneration() != spec.grantGeneration()
                    ? grantView(grant, value.displayName(), "实例已重新分配，原共享授权已撤销，须重新授权")
                    : instance.getSpec().blocked() ? grantView(grant, value.displayName(), "实例已被封锁")
                    : !instance.getSpec().ready() ? grantView(grant, value.displayName(), "实例尚未完成创建") : value)
                .defaultIfEmpty(grantView(grant, value.displayName(), "实例不存在")));
    }

    private record AccountBinding(Instant createdAt, String roleRevision) { }

    private static GrantModels.GrantView grantView(CallsignGrant grant, String displayName, String reason) {
        var spec = grant.getSpec();
        return new GrantModels.GrantView(grant.getMetadata().getName(), spec.callsignId(), spec.username(), displayName,
            grant.getMetadata().getVersion(), spec.active(), spec.p01(), spec.p02(), spec.p03(), reason == null,
            reason, spec.createdBy(), spec.createdAt(), spec.updatedBy(), spec.updatedAt(), grant.getPendingAudit() != null);
    }

    private Mono<CallsignGrant> savePendingAudit(CallsignGrant grant) {
        if (grant.getPendingAudit() == null) { return Mono.just(grant); }
        return audit.append(grant.getPendingAudit()).then(Mono.defer(() -> {
            grant.setPendingAudit(null);
            return operations.write(client.update(grant));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "授权配置已保存并按当前值生效，审计追加或确认失败；请读取当前配置后补记", error));
    }

    private static List<AuditEvent.Change> changes(CallsignGrant.Spec before, CallsignGrant.Spec next) {
        var changes = new ArrayList<AuditEvent.Change>();
        change(changes, "callsignId", before == null ? null : before.callsignId(), next.callsignId());
        change(changes, "username", before == null ? null : before.username(), next.username());
        change(changes, "accountCreatedAt", before == null ? null : before.accountCreatedAt(), next.accountCreatedAt());
        change(changes, "roleRevision", before == null ? null : before.roleRevision(), next.roleRevision());
        change(changes, "grantGeneration", before == null ? null : before.grantGeneration(), next.grantGeneration());
        change(changes, "active", before == null ? null : before.active(), next.active());
        change(changes, "p01", before == null ? null : before.p01(), next.p01());
        change(changes, "p02", before == null ? null : before.p02(), next.p02());
        change(changes, "p03", before == null ? null : before.p03(), next.p03());
        return changes;
    }

    private static void change(List<AuditEvent.Change> changes, String field, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changes.add(new AuditEvent.Change(field, before == null ? null : before.toString(), after == null ? null : after.toString()));
        }
    }

    private static AuditEvent event(CallsignGrant grant, String actor, Instant at, String action,
                                    String suffix, List<AuditEvent.Change> changes) {
        String id = grant.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, at, actor, grant.getSpec().callsignId(), "CallsignGrant", id, action, changes);
    }

    private static void levels(CallsignGrant.Level p01, CallsignGrant.Level p02, CallsignGrant.Level p03) {
        if (p01 == null || p02 == null || p03 == null) { throw InputText.invalid("须明确P01、P02和P03授权等级"); }
    }

    private static void requireNoPending(CallsignGrant grant) {
        if (grant.getPendingAudit() != null) { throw conflict("授权尚有审计待补记，请先补记后再调整"); }
    }

    private static void matchVersion(CallsignGrant grant, Long version) {
        requireVersion(version);
        if (!version.equals(grant.getMetadata().getVersion())) { throw conflict("授权已被修改，请重新读取后操作"); }
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前授权版本"); }
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }
}
