package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ReactiveExtensionClient;

class RoleRevisionTest {
    private final RoleService roles = mock(RoleService.class);
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final AccessControl access = new AccessControl(roles, client);
    private final User user = new User();
    private final Role operator = role(AccessControl.OPERATOR_ROLE);

    @BeforeEach
    void setUp() {
        user.setMetadata(RequestIdentity.metadata("alice"));
        user.getMetadata().setAnnotations(new HashMap<>());
        user.setSpec(new User.UserSpec());
        when(client.fetch(User.class, "alice")).thenReturn(Mono.just(user));
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role"));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(operator));
    }

    @Test
    void sameQslGroupSurvivesUnrelatedRoleAdjustment() {
        var original = revision();
        user.getMetadata().getAnnotations().put(User.REQUEST_TO_UPDATE, "2026-12-21T01:00:00Z");
        user.getSpec().setDisplayName("Updated");
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role", "article-editor"));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(role("article-view"), operator));
        assertThat(revision()).isEqualTo(original);

        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just(AccessControl.OPERATOR_ROLE));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.empty());
        assertThat(revision()).isEqualTo(original);
    }

    @Test
    void newApiRulesAndAdditionalTemplateDependenciesPreserveTheGroup() {
        var original = revision();
        operator.setRules(List.of(new Role.PolicyRule(new String[] {"console.api.qsl.halo.run"},
            new String[] {"new-resource"}, new String[0], new String[0], new String[] {"list"})));
        operator.getMetadata().setAnnotations(new HashMap<>());
        operator.getMetadata().getAnnotations().put(Role.UI_PERMISSIONS_ANNO, "[\"new-permission\"]");
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(operator, role("extra-feature")));
        assertThat(revision()).isEqualTo(original);
    }

    @Test
    void removingPrintPermissionDoesNotInvalidateAnOperatorsSharedGrants() {
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(operator, role(AccessControl.PRINT_ROLE)));
        var withPrinting = access.actorFor("alice").block();
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(operator));
        var withoutPrinting = access.actorFor("alice").block();

        assertThat(withPrinting.printTools()).isTrue();
        assertThat(withoutPrinting.printTools()).isFalse();
        assertThat(withoutPrinting.sharedRoleRevision()).isEqualTo(withPrinting.sharedRoleRevision());
    }

    @Test
    void currentGroupDistinguishesInheritedAdministrationSuperuserAndLossOfAccess() {
        var initial = revision();
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(operator, role(AccessControl.CALLSIGN_ADMIN_ROLE)));
        var manager = revision();
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.empty());
        var visitor = revision();
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("super-role"));
        assertThat(List.of(initial, manager, visitor, revision())).doesNotHaveDuplicates();

        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role"));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(operator));
        assertThat(revision()).isEqualTo(initial);
    }

    @Test
    void dependencyLookupErrorsRemainVisible() {
        var failure = new IllegalStateException("role lookup failed");
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.error(failure));
        assertThatThrownBy(this::revision).isSameAs(failure);
    }

    private String revision() {
        return access.actorFor("alice").block().sharedRoleRevision();
    }

    private static Role role(String name) {
        var role = new Role();
        role.setMetadata(RequestIdentity.metadata(name));
        return role;
    }
}
