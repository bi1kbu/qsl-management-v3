package com.bi1kbu.qsl.security;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.extension.RoleBinding;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.MetadataOperator;
import run.halo.app.extension.ReactiveExtensionClient;
import tools.jackson.databind.json.JsonMapper;

@Component
public class AccessControl {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public static final String CALLSIGN_ADMIN_ROLE = "qsl-management-callsign-admin";
    public static final String OPERATOR_ROLE = "qsl-management-operator";
    private static final Set<String> PLUGIN_ROLE_TEMPLATES = Set.of(
        CALLSIGN_ADMIN_ROLE, OPERATOR_ROLE, "qsl-management-public-receipt",
        "qsl-management-self-profile", "qsl-management-public-registration");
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
                    return new Actor(username, superuser, callsignAdmin, operator);
                }))
            .defaultIfEmpty(new Actor(username, false, false, false));
    }

    /** Role adjustments invalidate shared grants without coupling them to ordinary profile edits. */
    public Mono<String> roleRevision(String username) {
        var subject = new RoleBinding.Subject();
        subject.setKind(User.KIND);
        subject.setApiGroup(User.GROUP);
        subject.setName(username);
        return client.get(User.class, username).flatMap(user -> {
            var annotations = user.getMetadata().getAnnotations();
            var roleAdjustment = annotations == null ? null : annotations.get(User.REQUEST_TO_UPDATE);
            return roles.listRoleBindings(subject).collectList().flatMap(bindings -> {
                var directNames = new HashSet<String>();
                var components = new ArrayList<String>();
                components.add(RequestIdentity.digest("user", username, roleAdjustment));
                for (var binding : bindings) {
                    var ref = binding.getRoleRef();
                    components.add(RequestIdentity.digest("binding", identity(binding.getMetadata()),
                        ref.getApiGroup(), ref.getKind(), ref.getName()));
                    if (Role.GROUP.equals(ref.getApiGroup()) && Role.KIND.equals(ref.getKind())) {
                        directNames.add(ref.getName());
                    }
                }
                // Missing roots are a known role adjustment, not a failed grant-list lookup.
                var directComponents = Flux.fromIterable(directNames)
                    .flatMap(name -> client.fetch(Role.class, name)
                        .map(role -> RequestIdentity.digest("role", roleIdentity(role)))
                        .defaultIfEmpty(RequestIdentity.digest("missing-role", name)));
                var dependencyComponents = roles.listDependenciesFlux(directNames)
                    .filter(role -> !directNames.contains(role.getMetadata().getName()))
                    .distinct(role -> role.getMetadata().getName())
                    .map(role -> RequestIdentity.digest("role", roleIdentity(role)));
                return Flux.concat(directComponents, dependencyComponents)
                    .collectList()
                    .map(roleComponents -> {
                        components.addAll(roleComponents);
                        components.sort(String::compareTo);
                        return RequestIdentity.digest(components.toArray(String[]::new));
                    });
            });
        });
    }

    private static String roleIdentity(Role role) {
        var metadata = role.getMetadata();
        var annotations = metadata.getAnnotations() == null ? Map.<String, String>of() : metadata.getAnnotations();
        var labels = metadata.getLabels() == null ? Map.<String, String>of() : metadata.getLabels();
        var rules = role.getRules() == null ? new String[0] : role.getRules().stream()
            .map(rule -> RequestIdentity.digest(sortedValues(rule.getApiGroups()),
                sortedValues(rule.getResources()), sortedValues(rule.getResourceNames()),
                sortedValues(rule.getNonResourceURLs()), sortedValues(rule.getVerbs())))
            .toArray(String[]::new);
        var aggregateTargets = labels.entrySet().stream()
            .filter(entry -> entry.getKey().startsWith(Role.ROLE_AGGREGATE_LABEL_PREFIX)
                && "true".equals(entry.getValue()))
            .map(Map.Entry::getKey).toArray(String[]::new);
        // Halo deletes/recreates this plugin's fixed templates during stop/start and upgrade.
        // Only their managed identity survives deployment; custom role recreation is a change.
        boolean pluginTemplate = PLUGIN_ROLE_TEMPLATES.contains(metadata.getName())
            && "qsl-management-v3".equals(labels.get("plugin.halo.run/plugin-name"));
        return RequestIdentity.digest(metadata.getName(),
            pluginTemplate ? null : Objects.toString(metadata.getCreationTimestamp(), null), sortedValues(rules),
            annotationValues(annotations.get(Role.ROLE_DEPENDENCIES_ANNO)),
            annotationValues(annotations.get(Role.UI_PERMISSIONS_ANNO)), sortedValues(aggregateTargets));
    }

    private static String annotationValues(String json) {
        return sortedValues(json == null || json.isBlank() ? null : JSON.readValue(json, String[].class));
    }

    private static String sortedValues(String[] values) {
        return RequestIdentity.digest(values == null ? new String[0]
            : Arrays.stream(values).distinct().sorted().toArray(String[]::new));
    }

    private static String identity(MetadataOperator metadata) {
        return RequestIdentity.digest(metadata.getName(),
            Objects.toString(metadata.getCreationTimestamp(), null),
            Objects.toString(metadata.getVersion(), null));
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
                        boolean operator) {
    }
}
