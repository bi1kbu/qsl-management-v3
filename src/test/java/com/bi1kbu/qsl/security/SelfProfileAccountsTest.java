package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;

class SelfProfileAccountsTest {
    final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    final SelfProfileAccounts accounts = new SelfProfileAccounts(client);
    User user;
    @BeforeEach void prepare() {
        user = new User(); user.setMetadata(RequestIdentity.metadata("normal-user"));
        user.getMetadata().setCreationTimestamp(Instant.parse("2026-11-24T00:00:00Z")); user.setSpec(new User.UserSpec());
        when(client.fetch(eq(User.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(user));
    }
    @Test void authenticatedNormalUserNeedsNoOperatorRoleAndIdentityIsRechecked() {
        var authentication = new UsernamePasswordAuthenticationToken("normal-user", null, List.of());
        var account = accounts.current().contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)).block();
        assertThat(account.username()).isEqualTo("normal-user");
        assertThat(accounts.require(account).block()).isEqualTo(account);
        user.getSpec().setDisabled(true);
        assertThatThrownBy(() -> accounts.require(account).block()).isInstanceOf(ResponseStatusException.class);
    }
    @Test void deletedAndRecreatedSameNameDoesNotInheritOldIdentity() {
        var account = accounts.find("normal-user").block();
        user.getMetadata().setDeletionTimestamp(Instant.now());
        assertThatThrownBy(() -> accounts.require(account).block()).isInstanceOf(ResponseStatusException.class);
        user.getMetadata().setDeletionTimestamp(null); user.getMetadata().setCreationTimestamp(account.createdAt().plusSeconds(1));
        assertThatThrownBy(() -> accounts.require(account).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(accounts.find("normal-user").block()).isNotEqualTo(account);
    }
    @Test void anonymousOrUnauthenticatedSessionCannotReadAccount() {
        assertThatThrownBy(() -> accounts.current().block()).isInstanceOf(ResponseStatusException.class).hasMessageContaining("401");
        var anonymous = new AnonymousAuthenticationToken("key", "anonymous", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        assertThatThrownBy(() -> accounts.current().contextWrite(ReactiveSecurityContextHolder.withAuthentication(anonymous)).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("401");
        var unauthenticated = new UsernamePasswordAuthenticationToken("normal-user", null);
        assertThatThrownBy(() -> accounts.current().contextWrite(ReactiveSecurityContextHolder.withAuthentication(unauthenticated)).block())
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("401");
    }
    @Test void missingIdentityAndStorageErrorsAreNotTreatedAsEligible() {
        user.getMetadata().setCreationTimestamp(null);
        assertThatThrownBy(() -> accounts.find("normal-user").block()).isInstanceOf(ResponseStatusException.class);
        when(client.fetch(User.class, "normal-user")).thenReturn(Mono.error(new IllegalStateException("storage unavailable")));
        assertThatThrownBy(() -> accounts.find("normal-user").block()).hasMessage("storage unavailable");
    }
}
