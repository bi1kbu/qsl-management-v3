package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.time.Instant;
import java.util.HashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.extension.RoleBinding;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ReactiveExtensionClient;

class RoleRevisionTest {
    private final RoleService roles = mock(RoleService.class);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = new AccessControl(roles, client);
    private final User user = new User();
    private final Role direct = role("custom-role");
    private final Role operator = role(AccessControl.OPERATOR_ROLE);
    private final RoleBinding binding = binding("binding-a", "custom-role");

    @BeforeEach
    void setUp() {
        user.setMetadata(RequestIdentity.metadata("alice"));
        user.getMetadata().setAnnotations(new HashMap<>());
        user.getMetadata().setVersion(1L);
        when(client.get(User.class, "alice")).thenReturn(Mono.just(user));
        when(client.fetch(Role.class, "custom-role")).thenReturn(Mono.just(direct));
        when(roles.listRoleBindings(any(RoleBinding.Subject.class)))
            .thenReturn(Flux.just(binding));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(direct, operator));
    }

    @Test
    void roleStorageVersionsAndDerivedAnnotationsDoNotInvalidateGrant() {
        var original = revision();
        direct.getMetadata().setVersion(2L);
        operator.getMetadata().setVersion(2L);
        direct.getMetadata().setAnnotations(new HashMap<>());
        direct.getMetadata().getAnnotations().put(Role.ROLE_DEPENDENCY_RULES, "[]");
        direct.getMetadata().getAnnotations().put(Role.UI_PERMISSIONS_AGGREGATED_ANNO, "[]");
        direct.getMetadata().getAnnotations().put("rbac.authorization.halo.run/display-name", "Renamed");
        assertThat(revision()).isEqualTo(original);
    }

    @Test
    void declaredPermissionChangesAndRecreatedRoleIdentitiesInvalidateGrant() {
        var original = revision();
        direct.setRules(java.util.List.of(rule(new String[] {"instances"}, new String[] {"get"})));
        var directChanged = revision();
        assertThat(directChanged).isNotEqualTo(original);
        operator.getMetadata().setAnnotations(new HashMap<>());
        operator.getMetadata().getAnnotations().put(Role.ROLE_DEPENDENCIES_ANNO, "[\"another-role\"]");
        var dependencyChanged = revision();
        assertThat(dependencyChanged).isNotEqualTo(directChanged);
        operator.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T02:00:00Z"));
        assertThat(revision()).isNotEqualTo(dependencyChanged);
    }

    @Test
    void managedPluginTemplateRecreationPreservesGrantButPermissionChangeInvalidatesIt() {
        operator.getMetadata().setLabels(new HashMap<>());
        operator.getMetadata().getLabels().put("plugin.halo.run/plugin-name", "qsl-management-v3");
        var original = revision();
        operator.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T05:00:00Z"));
        operator.getMetadata().setVersion(0L);
        assertThat(revision()).isEqualTo(original);
        operator.getMetadata().setAnnotations(new HashMap<>());
        operator.getMetadata().getAnnotations().put(Role.UI_PERMISSIONS_ANNO, "[\"new-permission\"]");
        assertThat(revision()).isNotEqualTo(original);
    }

    @Test
    void pluginLabelDoesNotExemptArbitraryCustomRoleRecreation() {
        direct.getMetadata().setLabels(new HashMap<>());
        direct.getMetadata().getLabels().put("plugin.halo.run/plugin-name", "qsl-management-v3");
        var original = revision();
        direct.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T05:00:00Z"));
        assertThat(revision()).isNotEqualTo(original);
    }

    @Test
    void bindingVersionsAndRecreatedIdentitiesInvalidateExistingRevision() {
        var original = revision();
        binding.getMetadata().setVersion(2L);
        var changed = revision();
        assertThat(changed).isNotEqualTo(original);
        binding.getMetadata().setVersion(1L);
        binding.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T02:00:00Z"));
        assertThat(revision()).isNotEqualTo(original);
    }

    @Test
    void nativeRoleAdjustmentStampInvalidatesButOrdinaryUserEditsDoNot() {
        var original = revision();
        user.getMetadata().setVersion(2L);
        user.getSpec().setDisplayName("Changed display name");
        user.getSpec().setEmail("private@example.invalid");
        user.getSpec().setPassword("private-password");
        user.getMetadata().getAnnotations().put("unrelated", "profile change");
        assertThat(revision()).isEqualTo(original);
        user.getMetadata().getAnnotations().put(User.REQUEST_TO_UPDATE, "2026-10-20T01:00:00Z");
        var changed = revision();
        assertThat(changed).isNotEqualTo(original);
        assertThat(revision()).isEqualTo(changed);
        assertThat(changed).matches("[0-9a-f]{64}");
    }

    @Test
    void orderingOfBindingsAndDependenciesDoesNotChangeRevision() {
        var anotherBinding = binding("binding-b", "custom-role");
        when(roles.listRoleBindings(any(RoleBinding.Subject.class)))
            .thenReturn(Flux.just(binding, anotherBinding), Flux.just(anotherBinding, binding));
        when(roles.listDependenciesFlux(anySet()))
            .thenReturn(Flux.just(direct, operator), Flux.just(operator, direct));
        assertThat(revision()).isEqualTo(revision());
    }

    @Test
    void missingDirectRoleProducesStableRevisionAndRecreationInvalidatesIt() {
        var original = revision();
        when(client.fetch(Role.class, "custom-role")).thenReturn(Mono.empty());
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.empty());
        var missing = revision();
        assertThat(missing).isNotEqualTo(original);
        assertThat(revision()).isEqualTo(missing);
        direct.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T03:00:00Z"));
        when(client.fetch(Role.class, "custom-role")).thenReturn(Mono.just(direct));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(direct, operator));
        assertThat(revision()).isNotEqualTo(original).isNotEqualTo(missing);
    }

    @Test
    void directRoleReadFailureRemainsVisible() {
        when(client.fetch(Role.class, "custom-role"))
            .thenReturn(Mono.error(new IllegalStateException("role storage failed")));
        assertThatThrownBy(this::revision).hasMessageContaining("role storage failed");
    }

    @Test
    void declaredPermissionOrderingAndDuplicateEntriesDoNotChangeRevision() {
        direct.setRules(java.util.List.of(
            rule(new String[] {"instances", "qsos"}, new String[] {"get", "list"}),
            rule(new String[] {"cards"}, new String[] {"get"})));
        direct.getMetadata().setAnnotations(new HashMap<>());
        direct.getMetadata().getAnnotations().put(Role.ROLE_DEPENDENCIES_ANNO, "[\"a\",\"b\"]");
        direct.getMetadata().getAnnotations().put(Role.UI_PERMISSIONS_ANNO, "[\"use\",\"manage\"]");
        var original = revision();
        direct.setRules(java.util.List.of(
            rule(new String[] {"cards"}, new String[] {"get"}),
            rule(new String[] {"qsos", "instances", "qsos"}, new String[] {"list", "get"})));
        direct.getMetadata().getAnnotations().put(Role.ROLE_DEPENDENCIES_ANNO, "[ \"b\", \"a\", \"a\" ]");
        direct.getMetadata().getAnnotations().put(Role.UI_PERMISSIONS_ANNO, "[\"manage\",\"use\"]");
        assertThat(revision()).isEqualTo(original);
    }

    @Test
    void roleTemplateSemanticsCanReturnToPreviousRevisionWithoutClaimingHistory() {
        var original = revision();
        direct.getMetadata().setLabels(new HashMap<>());
        direct.getMetadata().getLabels().put(Role.ROLE_AGGREGATE_LABEL_PREFIX + "example", "true");
        assertThat(revision()).isNotEqualTo(original);
        direct.getMetadata().getLabels().clear();
        assertThat(revision()).isEqualTo(original);
    }

    private static Role.PolicyRule rule(String[] resources, String[] verbs) {
        return new Role.PolicyRule(new String[] {"console.api.qsl.halo.run"}, resources,
            new String[0], new String[0], verbs);
    }

    private String revision() {
        return access.roleRevision("alice").block();
    }

    private static Role role(String name) {
        var role = new Role();
        role.setMetadata(RequestIdentity.metadata(name));
        role.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T00:00:00Z"));
        role.getMetadata().setVersion(1L);
        return role;
    }

    private static RoleBinding binding(String name, String roleName) {
        var binding = RoleBinding.create("alice", roleName);
        binding.setMetadata(RequestIdentity.metadata(name));
        binding.getMetadata().setCreationTimestamp(Instant.parse("2026-10-20T00:00:00Z"));
        binding.getMetadata().setVersion(1L);
        return binding;
    }
}
