package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;

class AccessControlTest {
    private final RoleService roles = mock(RoleService.class);
    private final run.halo.app.extension.ReactiveExtensionClient client =
        mock(run.halo.app.extension.ReactiveExtensionClient.class);
    private final AccessControl access = new AccessControl(roles, client);

    @Test
    void acceptsRoleTemplateDependencyAndChecksAgainAfterRevocation() {
        activeUser("alice");
        var role = new Role();
        role.setMetadata(RequestIdentity.metadata(AccessControl.CALLSIGN_ADMIN_ROLE));
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role"));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(role), Flux.empty());
        var authentication = new UsernamePasswordAuthenticationToken("alice", null, List.of());
        assertThat(access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block().callsignAdmin())
            .isTrue();
        assertThatThrownBy(() -> access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block())
            .hasMessageContaining("403");
    }

    @Test
    void superRoleIsRecognizedWithoutUsernameSpecialCases() {
        activeUser("another-admin");
        when(roles.getRolesByUsername("another-admin")).thenReturn(Flux.just("super-role"));
        var authentication = new UsernamePasswordAuthenticationToken("another-admin", null, List.of());
        var actor = access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block();
        assertThat(actor.superuser()).isTrue();
        assertThat(actor.operator()).isTrue();
        assertThat(actor.username()).isEqualTo("another-admin");
    }

    @Test
    void operatorDependencyAllowsPrivateBusinessEntry() {
        activeUser("alice");
        var role = new Role();
        role.setMetadata(RequestIdentity.metadata(AccessControl.OPERATOR_ROLE));
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role"));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(role));
        var authentication = new UsernamePasswordAuthenticationToken("alice", null, List.of());
        var actor = access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block();
        assertThat(actor.operator()).isTrue();
        assertThat(actor.callsignAdmin()).isFalse();
        assertThat(actor.superuser()).isFalse();
    }

    @Test
    void targetRoleLookupReturnsVisitorAndObservesRevocation() {
        activeUser("alice");
        var role = new Role();
        role.setMetadata(RequestIdentity.metadata(AccessControl.OPERATOR_ROLE));
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role"));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(role), Flux.empty());
        assertThat(access.actorFor("alice").block().operator()).isTrue();
        assertThat(access.actorFor("alice").block())
            .isEqualTo(new AccessControl.Actor("alice", false, false, false));
    }

    @Test
    void authenticatedVisitorCannotEnterPrivateBusiness() {
        activeUser("admin");
        when(roles.getRolesByUsername("admin")).thenReturn(Flux.empty());
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.empty());
        var authentication = new UsernamePasswordAuthenticationToken("admin", null, List.of());
        assertThatThrownBy(() -> access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block())
            .hasMessageContaining("403");
    }

    @Test
    void anonymousIdentityNeverGetsBusinessAccess() {
        var authentication = new AnonymousAuthenticationToken("test-key", "anonymousUser",
            List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        assertThatThrownBy(() -> access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block())
            .hasMessageContaining("401");
        verifyNoInteractions(roles);
    }

    @Test
    void existingSessionLosesSuperuserAccessAsSoonAsAccountIsDisabled() {
        var user = activeUser("alice");
        when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("super-role"));
        var authentication = new UsernamePasswordAuthenticationToken("alice", null, List.of());
        assertThat(access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block().superuser()).isTrue();
        user.getSpec().setDisabled(true);
        assertThatThrownBy(() -> access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block())
            .hasMessageContaining("403");
        assertThat(access.actorFor("alice").block())
            .isEqualTo(new AccessControl.Actor("alice", false, false, false));
    }

    @Test
    void deletedAccountCannotResolveRoles() {
        var user = activeUser("alice");
        user.getMetadata().setDeletionTimestamp(Instant.now());
        assertThat(access.actorFor("alice").block())
            .isEqualTo(new AccessControl.Actor("alice", false, false, false));
        verifyNoInteractions(roles);
    }

    @Test
    void missingAccountCannotResolveRoles() {
        when(client.fetch(User.class, "alice")).thenReturn(Mono.empty());
        assertThat(access.actorFor("alice").block())
            .isEqualTo(new AccessControl.Actor("alice", false, false, false));
        verifyNoInteractions(roles);
    }

    @Test
    void accountLookupFailureIsPropagated() {
        var failure = new IllegalStateException("Halo user lookup failed");
        when(client.fetch(User.class, "alice")).thenReturn(Mono.error(failure));
        assertThatThrownBy(() -> access.actorFor("alice").block()).isSameAs(failure);
        verifyNoInteractions(roles);
    }

    private User activeUser(String username) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(username));
        user.setSpec(new User.UserSpec());
        when(client.fetch(User.class, username)).thenReturn(Mono.just(user));
        return user;
    }
}
