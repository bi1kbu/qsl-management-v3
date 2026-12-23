package com.bi1kbu.qsl.security;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.HashSet;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class AccessControl {
    public static final String CALLSIGN_ADMIN_ROLE = "qsl-management-callsign-admin";
    public static final String OPERATOR_ROLE = "qsl-management-operator";
    public static final String PRINT_ROLE = "qsl-management-print-read";
    private final RoleService roles;
    private final ReactiveExtensionClient client;

    public AccessControl(RoleService roles, ReactiveExtensionClient client) {
        this.roles = roles;
        this.client = client;
    }

    public Mono<Actor> currentActor() {
        return ReactiveSecurityContextHolder.getContext()
            .map(context -> context.getAuthentication())
            .filter(authentication -> authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                "请先登录")))
            .flatMap(authentication -> actorFor(authentication.getName()))
            .flatMap(actor -> actor.operator()
                ? Mono.just(actor)
                : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "需要操作员权限")));
    }

    public Mono<Actor> requireSuperuser(Actor actor) {
        return actorFor(actor.username()).filter(Actor::superuser)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "需要超级管理员权限")));
    }

    /** Resolves current role membership without granting access to private business endpoints. */
    public Mono<Actor> actorFor(String username) {
        return client.fetch(User.class, username)
            .filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getSpec() != null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .flatMap(user -> roles.getRolesByUsername(username)
                .collectList()
                .flatMap(directRoles -> resolveRoles(new HashSet<>(directRoles)))
                .map(roleNames -> {
                    boolean superuser = roleNames.contains("super-role");
                    boolean callsignAdmin = superuser || roleNames.contains(CALLSIGN_ADMIN_ROLE);
                    boolean operator = callsignAdmin || roleNames.contains(OPERATOR_ROLE);
                    return new Actor(username, superuser, callsignAdmin, operator,
                        superuser || roleNames.contains(PRINT_ROLE));
                }))
            .defaultIfEmpty(new Actor(username, false, false, false));
    }

    private Mono<Set<String>> resolveRoles(Set<String> directRoles) {
        if (directRoles.contains("super-role")) {
            return Mono.just(directRoles);
        }
        return roles.listDependenciesFlux(directRoles)
            .map(role -> role.getMetadata().getName())
            .collectList()
            .map(dependencies -> {
                directRoles.addAll(dependencies);
                return directRoles;
            });
    }

    public record Actor(String username, boolean superuser, boolean callsignAdmin,
                        boolean operator, boolean printTools) {
        public Actor(String username, boolean superuser, boolean callsignAdmin, boolean operator) {
            this(username, superuser, callsignAdmin, operator, superuser);
        }

        /** Grants follow the current QSL group, including an eventual return to that group. */
        public String sharedRoleRevision() {
            String group = superuser ? "super-role" : callsignAdmin ? CALLSIGN_ADMIN_ROLE
                : operator ? OPERATOR_ROLE : "visitor";
            return RequestIdentity.digest("qsl-grant-role-v2", username, group);
        }
    }
}
