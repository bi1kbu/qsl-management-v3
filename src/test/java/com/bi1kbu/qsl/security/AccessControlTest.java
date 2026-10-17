package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import run.halo.app.core.extension.Role;
import run.halo.app.core.user.service.RoleService;

class AccessControlTest {
    private final RoleService roles = mock(RoleService.class);
    private final AccessControl access = new AccessControl(roles);

    @Test
    void acceptsRoleTemplateDependencyAndChecksAgainAfterRevocation() {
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
        when(roles.getRolesByUsername("another-admin")).thenReturn(Flux.just("super-role"));
        var authentication = new UsernamePasswordAuthenticationToken("another-admin", null, List.of());
        var actor = access.currentActor().contextWrite(
            ReactiveSecurityContextHolder.withAuthentication(authentication)).block();
        assertThat(actor.superuser()).isTrue();
        assertThat(actor.username()).isEqualTo("another-admin");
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
}
