package com.bi1kbu.qsl.callsign;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.api.ApiModels;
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
import java.util.function.Supplier;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class CallsignService {
    private final ReactiveExtensionClient client;
    private final AuditWriter audit;
    private final CallsignOperations operations;
    private final CallsignAccess access;
    private final AccessControl actors;

    public CallsignService(ReactiveExtensionClient client, AuditWriter audit, CallsignOperations operations, AccessControl actors) {
        this.client = client;
        this.audit = audit;
        this.operations = operations;
        this.actors = actors;
        this.access = new CallsignAccess(client, actors);
    }

    public Mono<ApiModels.Instances> list(Actor actor) {
        return operations.run(() -> actors.actorFor(actor.username()).flatMap(this::listVisible));
    }

    private Mono<List<CallsignInstance>> candidates(Actor actor) {
            if (!actor.operator()) { return Mono.error(CallsignAccess.forbidden()); }
            var sort = Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name"));
            var owned = ListOptions.builder();
            if (!actor.superuser()) { owned.andQuery(equal("spec.ownerUsername", actor.username())); }
            Mono<List<CallsignInstance>> candidates = client.listAll(CallsignInstance.class, owned.build(), sort)
                .collectList();
            if (!actor.superuser()) {
                candidates = candidates.flatMap(own -> client.listAll(CallsignGrant.class,
                        ListOptions.builder().andQuery(equal("spec.username", actor.username())).build(), sort)
                    .concatMap(grant -> client.fetch(CallsignInstance.class, grant.getSpec().callsignId()))
                    .filter(instance -> instance.getSpec().ready())
                    .collectList().map(shared -> {
                        var merged = new java.util.LinkedHashMap<String, CallsignInstance>();
                        own.forEach(instance -> merged.put(instance.getMetadata().getName(), instance));
                        shared.forEach(instance -> merged.put(instance.getMetadata().getName(), instance));
                        return new ArrayList<>(merged.values());
                    }));
            }
            return candidates;
    }

    private Mono<ApiModels.Instances> listVisible(Actor actor) {
            return candidates(actor).flatMapMany(Flux::fromIterable)
                .concatMap(instance -> permissions(actor, instance)
                    .map(granted -> instance)
                    .onErrorResume(ResponseStatusException.class, error -> error.getStatusCode().value() == 403
                        ? Mono.empty() : Mono.error(error)))
                .collectList().flatMap(visible -> Flux.fromIterable(visible)
                    .filter(instance -> instance.getSpec().ready())
                    .concatMap(instance -> view(actor, instance)).collectList()
                    .map(items -> new ApiModels.Instances(items, visible.stream()
                        .filter(instance -> !instance.getSpec().ready())
                        .map(instance -> new ApiModels.IncompleteInstance(instance.getMetadata().getName(),
                            instance.getSpec().callsign(), instance.getSpec().ownerUsername(), instance.getSpec().createdAt()))
                        .toList(), actor.superuser() || actor.callsignAdmin(), actor.superuser(), actor.superuser())));
    }

    public Mono<ApiModels.Instance> create(Actor actor, ApiModels.CreateInstance input) {
        return operations.run(() -> actors.actorFor(actor.username()).flatMap(current -> {
            if (!current.superuser() && !current.callsignAdmin()) { return Mono.error(CallsignAccess.forbidden()); }
            String submittedCallsign = InputText.required(input.callsign(), "主呼号", 64);
            String id = RequestIdentity.name("instance", actor.username(), input.requestId());
            String digest = RequestIdentity.digest(CallsignProfile.mainCallsignKey(submittedCallsign));
            return client.fetch(CallsignInstance.class, id).switchIfEmpty(Mono.defer(() -> client.fetch(User.class, actor.username())
                .switchIfEmpty(Mono.error(CallsignAccess.forbidden())).flatMap(user -> {
                if (user.getMetadata().getCreationTimestamp() == null) {
                    return Mono.error(conflict("用户缺少账号创建标识，无法安全绑定所有者"));
                }
                String callsign = CallsignProfile.mainCallsign(submittedCallsign);
                Instant now = Instant.now();
                var instance = new CallsignInstance();
                instance.setMetadata(RequestIdentity.metadata(id));
                instance.setSpec(new CallsignInstance.Spec(callsign, actor.username(), "default-" + id,
                    false, false, actor.username(), now, actor.username(), now,
                    user.getMetadata().getCreationTimestamp(), 0));
                instance.setCreationDigest(digest);
                instance.setCreatedBySuperuser(current.superuser());
                instance.setPendingAudit(event(instance, actor, now, "CREATE", "create", List.of(
                    new AuditEvent.Change("callsign", null, callsign),
                    new AuditEvent.Change("ownerUsername", null, actor.username()),
                    new AuditEvent.Change("defaultActivityId", null, "default-" + id))));
                return requireAvailableMainCallsign(callsign, id)
                    .then(Mono.defer(() -> operations.write(client.create(instance))));
            }))).flatMap(instance -> {
                var spec = instance.getSpec();
                String original = instance.getCreationDigest() == null
                    ? RequestIdentity.digest(spec.callsign()) : instance.getCreationDigest();
                // Earlier versions fingerprinted the trimmed input before normalizing its case.
                boolean sameRequest = original.equals(digest)
                    || original.equals(RequestIdentity.digest(submittedCallsign));
                if (!sameRequest || !spec.createdBy().equals(actor.username())) {
                    return Mono.error(conflict("此请求编号已用于其他实例创建内容，请重新发起"));
                }
                return permissions(actor, instance).flatMap(granted -> spec.ready()
                    ? Mono.just(instance) : granted.manageGrants() ? completeDefaultActivity(instance)
                        : Mono.error(CallsignAccess.forbidden()));
            }).flatMap(instance -> view(actor, instance));
        }));
    }

    public Mono<ApiModels.Instance> complete(Actor actor, String callsignId) {
        return operations.run(() -> requireGrantManager(actor, callsignId, false)
            .flatMap(instance -> instance.getSpec().ready() ? Mono.just(instance) : completeDefaultActivity(instance))
            .flatMap(instance -> view(actor, instance)));
    }

    public Mono<CallsignInstance> requireAccessible(Actor actor, String callsignId) {
        return requireVisible(actor, callsignId).flatMap(instance -> permissions(actor, instance).thenReturn(instance)).map(instance -> {
            if (!instance.getSpec().ready()) {
                throw conflict("呼号实例尚未完成创建，请从实例管理继续创建");
            }
            return instance;
        });
    }

    private Mono<CallsignInstance> requireVisible(Actor actor, String callsignId) {
        return client.fetch(CallsignInstance.class, callsignId)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "呼号实例不存在")));
    }

    public Mono<ApiModels.Instance> get(Actor actor, String callsignId) {
        return requireAccessible(actor, callsignId).flatMap(instance -> view(actor, instance));
    }

    public Mono<ApiModels.Instances> listCardInstances(Actor actor) {
        return operations.run(() -> actors.actorFor(actor.username()).flatMap(current ->
            candidates(current).flatMapMany(Flux::fromIterable)
                .filter(instance -> instance.getSpec().ready())
                .concatMap(instance -> cardPermissions(current, instance)
                    .flatMap(granted -> view(instance, granted))
                    .onErrorResume(ResponseStatusException.class, error -> error.getStatusCode().value() == 403
                        ? Mono.empty() : Mono.error(error)))
                .collectList().map(items -> new ApiModels.Instances(items, List.of(),
                    current.callsignAdmin(), current.superuser(), current.superuser(), current.superuser()))));
    }

    public Mono<ApiModels.Instance> cardContext(Actor actor, String callsignId) {
        return requireCardAccessible(actor, callsignId).flatMap(instance -> cardPermissions(actor, instance)
            .flatMap(granted -> view(instance, granted)));
    }

    public Mono<ApiModels.Instance> editProfile(Actor actor, String callsignId, ApiModels.EditProfile input) {
        return operations.run(() -> requireOperation(actor, callsignId, PermissionNode.P01).flatMap(instance -> {
            if (input.version() == null || input.version() < 0) {
                return Mono.error(InputText.invalid("须提供当前基本资料版本"));
            }
            if (instance.getPendingAudit() != null) {
                return Mono.error(conflict("基本资料尚有审计待补记，请先补记后再编辑"));
            }
            if (!input.version().equals(instance.getMetadata().getVersion())) {
                return Mono.error(conflict("基本资料已被修改，请重新读取后操作"));
            }
            String callsign = CallsignProfile.mainCallsign(input.callsign());
            var profile = CallsignProfile.validate(input);
            var spec = instance.getSpec();
            var changes = profileChanges(spec.callsign(), profileOf(instance), callsign, profile);
            if (changes.isEmpty()) {
                return Mono.just(instance);
            }
            return requireAvailableMainCallsign(callsign, callsignId).then(Mono.defer(() -> {
                // M0 had no profile edit. Capture the original command before its first correction.
                if (instance.getCreationDigest() == null) {
                    instance.setCreationDigest(RequestIdentity.digest(spec.callsign()));
                }
                Instant now = Instant.now();
                instance.setSpec(new CallsignInstance.Spec(callsign, spec.ownerUsername(), spec.defaultActivityId(),
                    spec.ready(), spec.blocked(), spec.createdBy(), spec.createdAt(), actor.username(), now,
                    spec.ownerAccountCreatedAt(), spec.grantGeneration()));
                instance.setProfile(profile);
                instance.setPendingAudit(event(instance, actor, now, "MANUAL_UPDATE", "edit:" + UUID.randomUUID(), changes));
                return operations.write(client.update(instance)).flatMap(this::savePendingAudit);
            }));
        }).flatMap(instance -> view(actor, instance)));
    }

    /** Keep the availability check and invitation signup ordered against instance creation and renaming. */
    public <T> Mono<T> withUnusedMainCallsign(String callsign, Supplier<Mono<T>> operation) {
        return operations.run(() -> requireAvailableMainCallsign(callsign, null).then(Mono.defer(operation)));
    }

    private Mono<Void> requireAvailableMainCallsign(String callsign, String currentId) {
        String key = CallsignProfile.mainCallsignKey(callsign);
        // 与实例写入共用串行队列；未完成、封锁及其他所有者的实例也保留呼号。
        return client.listAll(CallsignInstance.class, ListOptions.builder().build(), Sort.unsorted())
            .any(instance -> !Objects.equals(currentId, instance.getMetadata().getName())
                && key.equals(CallsignProfile.mainCallsignKey(instance.getSpec().callsign())))
            .flatMap(used -> used
                ? Mono.error(conflict("主呼号已被其他实例使用，请使用不同的主呼号")) : Mono.empty());
    }

    public Mono<ApiModels.Instance> retryAudit(Actor actor, String callsignId) {
        return operations.run(() -> requireAuditRecovery(actor, callsignId, PermissionNode.P01)
            .flatMap(this::savePendingAudit).flatMap(instance -> view(actor, instance)));
    }

    private Mono<CallsignInstance> completeDefaultActivity(CallsignInstance instance) {
        var spec = instance.getSpec();
        return client.fetch(Activity.class, spec.defaultActivityId()).switchIfEmpty(Mono.defer(() -> {
            var activity = new Activity();
            activity.setMetadata(RequestIdentity.metadata(spec.defaultActivityId()));
            activity.setSpec(new Activity.Spec(instance.getMetadata().getName(), "默认活动", true,
                spec.createdBy(), spec.createdAt(), spec.createdBy(), spec.createdAt()));
            activity.setPendingAudit(new AuditEvent(spec.defaultActivityId() + ":create", spec.createdAt(),
                spec.createdBy(), instance.getMetadata().getName(), "Activity", spec.defaultActivityId(), "CREATE",
                List.of(new AuditEvent.Change("name", null, "默认活动"),
                    new AuditEvent.Change("callsignId", null, instance.getMetadata().getName()),
                    new AuditEvent.Change("defaultActivity", null, "true"))));
            return operations.write(client.create(activity));
        })).flatMap(activity -> {
            verifyDefaultActivity(instance, activity);
            return savePendingAudit(instance).flatMap(saved -> saveActivityAudit(activity).then(Mono.defer(() -> {
                saved.setSpec(saved.getSpec().completed());
                return operations.write(client.update(saved));
            })));
        });
    }

    Mono<CallsignInstance> savePendingAudit(CallsignInstance instance) {
        if (instance.getPendingAudit() == null) {
            return Mono.just(instance);
        }
        return audit.append(instance.getPendingAudit()).then(Mono.defer(() -> {
            instance.setPendingAudit(null);
            return operations.write(client.update(instance));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "呼号业务已保存，审计追加或确认失败；请查询资料并补记，创建未完成时请从实例管理继续创建", error));
    }

    private Mono<Activity> saveActivityAudit(Activity activity) {
        if (activity.getPendingAudit() == null) {
            return Mono.just(activity);
        }
        return audit.append(activity.getPendingAudit()).then(Mono.defer(() -> {
            activity.setPendingAudit(null);
            return operations.write(client.update(activity));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "默认活动已保存，审计追加或确认失败；请从实例管理继续创建", error));
    }

    private Mono<ApiModels.Instance> view(Actor actor, CallsignInstance instance) {
        return permissions(actor, instance).flatMap(granted -> view(instance, granted));
    }

    private Mono<ApiModels.Instance> view(CallsignInstance instance, ApiModels.InstancePermissions granted) {
        var spec = instance.getSpec();
        return client.fetch(Activity.class, spec.defaultActivityId())
            .switchIfEmpty(Mono.error(conflict("默认活动缺失，需要核对实例数据")))
            .map(activity -> {
                verifyDefaultActivity(instance, activity);
                return new ApiModels.Instance(instance.getMetadata().getName(), spec.callsign(), spec.ownerUsername(),
                    spec.createdAt(), new ApiModels.DefaultActivity(activity.getMetadata().getName(), activity.getSpec().name()),
                    granted, instance.getMetadata().getVersion(), profileOf(instance), spec.updatedBy(), spec.updatedAt(),
                    instance.getPendingAudit() != null, spec.blocked());
            });
    }

    private static CallsignProfile profileOf(CallsignInstance instance) {
        return instance.getProfile() == null ? CallsignProfile.empty() : instance.getProfile();
    }

    private static List<AuditEvent.Change> profileChanges(String oldCallsign, CallsignProfile before,
                                                         String callsign, CallsignProfile after) {
        var changes = new ArrayList<AuditEvent.Change>();
        change(changes, "callsign", oldCallsign, callsign);
        change(changes, "grid", before.grid(), after.grid());
        change(changes, "addressLine1", before.addressLine1(), after.addressLine1());
        change(changes, "addressLine2", before.addressLine2(), after.addressLine2());
        change(changes, "recipient", before.recipient(), after.recipient());
        change(changes, "postalCode", before.postalCode(), after.postalCode());
        change(changes, "country", before.country(), after.country());
        change(changes, "phone", before.phone(), after.phone());
        change(changes, "email", before.email(), after.email());
        change(changes, "addressLine1En", before.addressLine1En(), after.addressLine1En());
        change(changes, "addressLine2En", before.addressLine2En(), after.addressLine2En());
        change(changes, "recipientEn", before.recipientEn(), after.recipientEn());
        change(changes, "postalCodeEn", before.postalCodeEn(), after.postalCodeEn());
        change(changes, "countryEn", before.countryEn(), after.countryEn());
        change(changes, "phoneEn", before.phoneEn(), after.phoneEn());
        change(changes, "emailEn", before.emailEn(), after.emailEn());
        return changes;
    }

    private static void change(List<AuditEvent.Change> changes, String field, String before, String after) {
        if (!Objects.equals(before, after)) {
            changes.add(new AuditEvent.Change(field, before, after));
        }
    }

    private static AuditEvent event(CallsignInstance instance, Actor actor, Instant now, String action,
                                    String suffix, List<AuditEvent.Change> changes) {
        String id = instance.getMetadata().getName();
        return new AuditEvent(id + ":" + suffix, now, actor.username(), id, "CallsignInstance", id, action, changes);
    }

    private static void verifyDefaultActivity(CallsignInstance instance, Activity activity) {
        if (!activity.getSpec().defaultActivity()
            || !activity.getSpec().callsignId().equals(instance.getMetadata().getName())) {
            throw conflict("默认活动关联不一致，需要核对实例数据");
        }
    }

    public Mono<ApiModels.InstancePermissions> permissions(Actor actor, CallsignInstance instance) {
        return access.permissions(actor, instance);
    }

    public Mono<ApiModels.InstancePermissions> cardPermissions(Actor actor, CallsignInstance instance) {
        return access.cardPermissions(actor, instance);
    }

    public Mono<CallsignInstance> requireCardAccessible(Actor actor, String callsignId) {
        return requireVisible(actor, callsignId).flatMap(instance -> cardPermissions(actor, instance)
            .thenReturn(instance)).map(instance -> {
                if (!instance.getSpec().ready()) { throw conflict("呼号实例尚未完成创建"); }
                return instance;
            });
    }

    public Mono<CallsignInstance> requireCardContinuation(Actor actor, String callsignId) {
        return requireCardAccessible(actor, callsignId).flatMap(instance -> cardPermissions(actor, instance)
            .flatMap(granted -> granted.canContinueCards() ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<CallsignInstance> requireCardManagement(Actor actor, String callsignId) {
        return requireCardAccessible(actor, callsignId).flatMap(instance -> cardPermissions(actor, instance)
            .flatMap(granted -> granted.canManageExistingCards() ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<CallsignInstance> requireCardAuditRecovery(Actor actor, String callsignId) {
        return requireCardAccessible(actor, callsignId).flatMap(instance -> cardPermissions(actor, instance)
            .flatMap(granted -> granted.p03AuditRecovery() ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<Actor> requireParcelAdministrator(Actor actor) {
        return actors.actorFor(actor.username()).filter(Actor::superuser)
            .switchIfEmpty(Mono.error(CallsignAccess.forbidden()));
    }

    public Mono<CallsignInstance> requireOperation(Actor actor, String callsignId, PermissionNode node) {
        return requireAccessible(actor, callsignId).flatMap(instance -> permissions(actor, instance)
            .flatMap(granted -> operates(granted, node) ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<CallsignInstance> requireManagement(Actor actor, String callsignId, PermissionNode node) {
        return requireAccessible(actor, callsignId).flatMap(instance -> permissions(actor, instance)
            .flatMap(granted -> manages(granted, node) ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<CallsignInstance> requireGrantManager(Actor actor, String callsignId) {
        return requireGrantManager(actor, callsignId, true);
    }

    private Mono<CallsignInstance> requireGrantManager(Actor actor, String callsignId, boolean ready) {
        return (ready ? requireAccessible(actor, callsignId) : requireVisible(actor, callsignId))
            .flatMap(instance -> permissions(actor, instance).flatMap(granted -> granted.manageGrants()
                ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<CallsignInstance> requireAuditRecovery(Actor actor, String callsignId, PermissionNode node) {
        return requireAccessible(actor, callsignId).flatMap(instance -> permissions(actor, instance)
            .flatMap(granted -> operates(granted, node) || (instance.getSpec().blocked() && granted.readAudit())
                ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    public Mono<CallsignInstance> requireGrantRead(Actor actor, String callsignId) {
        return requireAuditAccess(actor, callsignId);
    }

    public Mono<CallsignInstance> requireAuditAccess(Actor actor, String callsignId) {
        return requireAccessible(actor, callsignId).flatMap(instance -> permissions(actor, instance)
            .flatMap(granted -> granted.readAudit() ? Mono.just(instance) : Mono.error(CallsignAccess.forbidden())));
    }

    private static boolean operates(ApiModels.InstancePermissions granted, PermissionNode node) {
        return switch (node) { case P01 -> granted.p01Operate(); case P02 -> granted.p02Operate(); case P03 -> granted.p03Operate(); };
    }

    private static boolean manages(ApiModels.InstancePermissions granted, PermissionNode node) {
        return switch (node) { case P01 -> granted.p01Manage(); case P02 -> granted.p02Manage(); case P03 -> granted.p03Manage(); };
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
