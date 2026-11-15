package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.notification.UserIdentity;

/** Resolves the current bound owner without changing the business event's audit actor. */
@Component
public class ApplicationNotificationAuthor {
    private final ReactiveExtensionClient client;
    private final AccessControl access;

    public ApplicationNotificationAuthor(ReactiveExtensionClient client, AccessControl access) {
        this.client = client;
        this.access = access;
    }

    public Mono<UserIdentity> resolve(String scope) {
        return Mono.defer(() -> client.fetch(CallsignInstance.class, scope))
            .filter(instance -> instance.getSpec() != null
                && instance.getSpec().ownerUsername() != null
                && !instance.getSpec().ownerUsername().isBlank()
                && instance.getSpec().ownerAccountCreatedAt() != null)
            .flatMap(instance -> {
                var owner = instance.getSpec();
                return client.fetch(User.class, owner.ownerUsername())
                    .filter(user -> owner.ownerAccountCreatedAt()
                        .equals(user.getMetadata().getCreationTimestamp()))
                    .flatMap(user -> access.actorFor(owner.ownerUsername()))
                    .filter(AccessControl.Actor::callsignAdmin)
                    .map(actor -> UserIdentity.of(actor.username()));
            })
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "实例当前所有者不可作为通知主体，请联系管理员")));
    }
}
