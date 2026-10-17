package com.bi1kbu.qsl.security;

import java.util.HashSet;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.user.service.RoleService;

@Component
public class AccessControl {
    public static final String CALLSIGN_ADMIN_ROLE = "qsl-management-callsign-admin";
    private final RoleService roles;

    public AccessControl(RoleService roles) {
        this.roles = roles;
    }

    public Mono<Actor> currentActor() {
        return ReactiveSecurityContextHolder.getContext()
            .map(context -> context.getAuthentication())
            .filter(authentication -> authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                "请先登录")))
            .flatMap(authentication -> roles.getRolesByUsername(authentication.getName())
                .collectList()
                .flatMap(directRoles -> resolveRoles(new HashSet<>(directRoles)))
                .map(roleNames -> new Actor(authentication.getName(),
                    roleNames.contains("super-role"),
                    roleNames.contains(CALLSIGN_ADMIN_ROLE))))
            .flatMap(actor -> actor.superuser() || actor.callsignAdmin()
                ? Mono.just(actor)
                : Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "需要呼号管理员权限")));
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

    public record Actor(String username, boolean superuser, boolean callsignAdmin) {
    }
}
