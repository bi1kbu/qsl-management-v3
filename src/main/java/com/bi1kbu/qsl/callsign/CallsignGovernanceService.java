package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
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
import run.halo.app.extension.ReactiveExtensionClient;

/** Superuser actions on the existing instance, including incomplete and blocked instances. */
@Component
public class CallsignGovernanceService {
    private final ReactiveExtensionClient client;
    private final CallsignOperations operations;
    private final AccessControl access;
    private final AuditWriter audit;

    public CallsignGovernanceService(ReactiveExtensionClient client, CallsignOperations operations,
                                     AccessControl access, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.access = access;
        this.audit = audit;
    }

    public Mono<GovernanceModels.Instances> list(Actor actor) {
        return operations.run(() -> requireSuperuser(actor).thenMany(Flux.defer(() -> client.listAll(CallsignInstance.class,
                ListOptions.builder().build(), Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
                    Sort.Order.asc("metadata.name")))))
            .map(CallsignGovernanceService::view).collectList().map(GovernanceModels.Instances::new));
    }

    public Mono<GovernanceModels.View> get(Actor actor, String callsignId) {
        return requireSuperuser(actor).then(Mono.defer(() -> instance(callsignId)))
            .map(CallsignGovernanceService::view);
    }

    public Mono<GovernanceModels.Target> target(Actor actor, String callsignId, String username) {
        return requireSuperuser(actor).then(Mono.defer(() -> instance(callsignId)))
            .then(Mono.defer(() -> account(username)))
            .flatMap(user -> access.actorFor(user.getMetadata().getName())
                .map(target -> new GovernanceModels.Target(user.getMetadata().getName(),
                    user.getSpec().getDisplayName(), user.getMetadata().getCreationTimestamp(),
                    target.callsignAdmin() && !Boolean.TRUE.equals(user.getSpec().getDisabled())
                        && user.getMetadata().getCreationTimestamp() != null)));
    }

    public Mono<GovernanceModels.View> changeOwner(Actor actor, String callsignId,
                                                  GovernanceModels.OwnerChange input) {
        return operations.run(() -> requireSuperuser(actor).flatMap(current -> instance(callsignId)
            .flatMap(instance -> {
                requireVersion(instance, input.version());
                requireNoPending(instance);
                return account(input.username()).flatMap(user -> access.actorFor(user.getMetadata().getName())
                    .flatMap(target -> {
                        var identity = user.getMetadata().getCreationTimestamp();
                        if (!target.callsignAdmin() || Boolean.TRUE.equals(user.getSpec().getDisabled())
                            || identity == null) {
                            return Mono.error(InputText.invalid("接续对象须为具有账号创建标识的有效呼号管理员"));
                        }
                        if (!identity.equals(input.accountCreatedAt())) {
                            return Mono.error(conflict("目标账号身份已改变，请重新查验后操作"));
                        }
                        var before = instance.getSpec();
                        String username = user.getMetadata().getName();
                        if (before.ownerUsername().equals(username)
                            && Objects.equals(before.ownerAccountCreatedAt(), identity)) {
                            return Mono.just(instance);
                        }
                        if (before.grantGeneration() == Long.MAX_VALUE) {
                            return Mono.error(conflict("授权代际已达上限，请核对实例数据"));
                        }
                        Instant now = Instant.now();
                        instance.setSpec(new CallsignInstance.Spec(before.callsign(), username,
                            before.defaultActivityId(), before.ready(), before.blocked(),
                            before.createdBy(), before.createdAt(), current.username(), now, identity,
                            before.grantGeneration() + 1));
                        instance.setPendingAudit(new AuditEvent(callsignId + ":owner:" + UUID.randomUUID(),
                            now, current.username(), callsignId, "CallsignInstance", callsignId,
                            "CHANGE_OWNER", List.of(
                                new AuditEvent.Change("ownerUsername", before.ownerUsername(), username),
                                new AuditEvent.Change("ownerAccountCreatedAt",
                                    Objects.toString(before.ownerAccountCreatedAt(), null), identity.toString()),
                                new AuditEvent.Change("grantGeneration", Long.toString(before.grantGeneration()),
                                    Long.toString(before.grantGeneration() + 1)))));
                        return operations.write(client.update(instance)).flatMap(this::savePendingAudit);
                    }));
            }))).map(CallsignGovernanceService::view);
    }

    public Mono<GovernanceModels.View> setBlocked(Actor actor, String callsignId,
                                                 GovernanceModels.BlockChange input) {
        return operations.run(() -> requireSuperuser(actor).flatMap(current -> instance(callsignId)
            .flatMap(instance -> {
                requireVersion(instance, input.version());
                requireNoPending(instance);
                if (input.blocked() == null) { return Mono.error(InputText.invalid("须提供封锁状态")); }
                var before = instance.getSpec();
                if (before.blocked() == input.blocked()) { return Mono.just(instance); }
                Instant now = Instant.now();
                instance.setSpec(new CallsignInstance.Spec(before.callsign(), before.ownerUsername(),
                    before.defaultActivityId(), before.ready(), input.blocked(), before.createdBy(),
                    before.createdAt(), current.username(), now, before.ownerAccountCreatedAt(), before.grantGeneration()));
                instance.setPendingAudit(new AuditEvent(callsignId + ":block:" + UUID.randomUUID(), now,
                    current.username(), callsignId, "CallsignInstance", callsignId,
                    input.blocked() ? "BLOCK" : "UNBLOCK", List.of(new AuditEvent.Change("blocked",
                        Boolean.toString(before.blocked()), input.blocked().toString()))));
                return operations.write(client.update(instance)).flatMap(this::savePendingAudit);
            }))).map(CallsignGovernanceService::view);
    }

    public Mono<GovernanceModels.View> retryAudit(Actor actor, String callsignId) {
        return operations.run(() -> requireSuperuser(actor).then(Mono.defer(() -> instance(callsignId)))
            .flatMap(this::savePendingAudit)).map(CallsignGovernanceService::view);
    }

    private Mono<Actor> requireSuperuser(Actor actor) {
        return access.actorFor(actor.username()).flatMap(current -> current.superuser() ? Mono.just(current)
            : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要超级管理员权限")));
    }

    private Mono<CallsignInstance> instance(String id) {
        return client.fetch(CallsignInstance.class, id).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.NOT_FOUND, "呼号实例不存在")));
    }

    private Mono<User> account(String value) {
        String username = InputText.required(value, "用户名", 256);
        return client.fetch(User.class, username)
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null && user.getSpec() != null)
            .switchIfEmpty(Mono.error(InputText.invalid("用户不存在，请核对准确用户名")));
    }

    private static void requireVersion(CallsignInstance instance, Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前实例版本"); }
        if (!version.equals(instance.getMetadata().getVersion())) {
            throw conflict("呼号实例已被修改，请重新读取后操作");
        }
    }

    private static void requireNoPending(CallsignInstance instance) {
        if (instance.getPendingAudit() != null) { throw conflict("实例尚有审计待补记，请先补记后操作"); }
    }

    private Mono<CallsignInstance> savePendingAudit(CallsignInstance instance) {
        if (instance.getPendingAudit() == null) { return Mono.just(instance); }
        return audit.append(instance.getPendingAudit()).then(Mono.defer(() -> {
            instance.setPendingAudit(null);
            return operations.write(client.update(instance));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "实例治理事实已保存并生效，审计追加或确认失败；请读取当前记录后补记", error));
    }

    private static GovernanceModels.View view(CallsignInstance instance) {
        var spec = instance.getSpec();
        return new GovernanceModels.View(instance.getMetadata().getName(), spec.callsign(),
            spec.ownerUsername(), spec.ownerAccountCreatedAt(), spec.ownerAccountCreatedAt() == null,
            spec.ready(), spec.blocked(), instance.getMetadata().getVersion(), spec.createdBy(),
            spec.createdAt(), spec.updatedBy(), spec.updatedAt(), instance.getPendingAudit() != null);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
