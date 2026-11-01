package com.bi1kbu.qsl.callsign;

import com.bi1kbu.qsl.api.ApiModels.InstancePermissions;
import com.bi1kbu.qsl.security.AccessControl;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;

/** Resolves current instance permissions without relying on grant-list indexes. */
public class CallsignAccess {
    private final ReactiveExtensionClient client;
    private final AccessControl access;

    public CallsignAccess(ReactiveExtensionClient client, AccessControl access) {
        this.client = client;
        this.access = access;
    }

    public Mono<InstancePermissions> permissions(Actor actor, CallsignInstance instance) {
        return access.actorFor(actor.username()).flatMap(current -> currentPermissions(current, instance));
    }

    /** Existing cards retain authorization; blocking still stops new business. */
    public Mono<InstancePermissions> cardPermissions(Actor actor, CallsignInstance instance) {
        return access.actorFor(actor.username()).flatMap(current -> accountPermissions(current, instance)
            .map(granted -> !instance.getSpec().blocked() ? granted
                : new InstancePermissions(false, false, false, false, false, false,
                    false, current.superuser(), granted.viewDeletedCards(), granted.readReceiptLink(),
                    false, false, granted.p03AuditRecovery(), granted.p03Operate(), granted.p03Manage())));
    }

    private Mono<InstancePermissions> currentPermissions(Actor actor, CallsignInstance instance) {
        var spec = instance.getSpec();
        if (actor.superuser()) {
            return Mono.just(spec.blocked()
                ? new InstancePermissions(false, false, false, false, false, false, false, true, true, false, true, true, true)
                : all(true));
        }
        if (spec.blocked()) { return Mono.error(forbidden()); }
        return accountPermissions(actor, instance);
    }

    private Mono<InstancePermissions> accountPermissions(Actor actor, CallsignInstance instance) {
        var spec = instance.getSpec();
        if (actor.superuser()) { return Mono.just(all(true)); }
        if (!actor.operator()) { return Mono.error(forbidden()); }
        if (spec.ownerUsername().equals(actor.username()) && actor.callsignAdmin()) {
            return client.fetch(User.class, actor.username())
                .filter(user -> spec.ownerAccountCreatedAt() != null
                    && spec.ownerAccountCreatedAt().equals(user.getMetadata().getCreationTimestamp()))
                .map(user -> all(true)).switchIfEmpty(sharedPermissions(actor, instance));
        }
        return sharedPermissions(actor, instance);
    }

    private Mono<InstancePermissions> sharedPermissions(Actor actor, CallsignInstance instance) {
        return client.fetch(CallsignGrant.class, CallsignGrant.name(instance.getMetadata().getName(), actor.username()))
            .filter(grant -> grant.getSpec().active()
                && grant.getSpec().grantGeneration() == instance.getSpec().grantGeneration()
                && grant.getSpec().callsignId().equals(instance.getMetadata().getName())
                && grant.getSpec().username().equals(actor.username()))
            .flatMap(grant -> client.fetch(User.class, actor.username())
                .filter(user -> matchesAccount(grant, user))
                .flatMap(user -> access.roleRevision(actor.username())
                    .filter(revision -> revision.equals(grant.getSpec().roleRevision()))
                    .map(revision -> fromGrant(grant))))
            .switchIfEmpty(Mono.error(forbidden()));
    }

    public static boolean matchesAccount(CallsignGrant grant, User user) {
        return user.getMetadata().getDeletionTimestamp() == null && user.getSpec() != null
            && !Boolean.TRUE.equals(user.getSpec().getDisabled())
            && grant.getSpec().accountCreatedAt() != null
            && Objects.equals(grant.getSpec().accountCreatedAt(), user.getMetadata().getCreationTimestamp());
    }

    private static InstancePermissions fromGrant(CallsignGrant grant) {
        var spec = grant.getSpec();
        return new InstancePermissions(spec.p01().operates(), spec.p01().manages(),
            spec.p02().operates(), spec.p02().manages(), spec.p03().operates(), spec.p03().manages(),
            false, false, spec.p03().operates(), spec.p03().operates(),
            spec.p01().operates(), spec.p02().operates(), spec.p03().operates());
    }

    private static InstancePermissions all(boolean enabled) {
        return new InstancePermissions(enabled, enabled, enabled, enabled, enabled, enabled,
            enabled, enabled, enabled, enabled, enabled, enabled, enabled);
    }

    static ResponseStatusException forbidden() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问此呼号实例或实例已被封锁");
    }
}
