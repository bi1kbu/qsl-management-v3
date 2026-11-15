package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.security.AccessControl;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.Role;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.RoleService;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.notification.UserIdentity;

class ApplicationNotificationAuthorTest {
    private static final String SCOPE = "instance-a";
    private static final Instant CREATED = Instant.parse("2026-11-01T00:00:00Z");
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final RoleService roles = mock(RoleService.class);
    private final ApplicationNotificationAuthor author =
        new ApplicationNotificationAuthor(client, new AccessControl(roles, client));
    private CallsignInstance instance;
    private User owner;

    @BeforeEach
    void setUp() {
        instance = new CallsignInstance();
        instance.setMetadata(RequestIdentity.metadata(SCOPE));
        bindOwner("alice", CREATED);
        when(client.fetch(CallsignInstance.class, SCOPE)).thenReturn(Mono.just(instance));
        owner = account("alice", CREATED);
        when(roles.getRolesByUsername("alice"))
            .thenReturn(Flux.just(AccessControl.CALLSIGN_ADMIN_ROLE));
        when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.empty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "inherited", "superuser"})
    void resolvesTheBoundOwnerUsingCurrentNativeRolesEvenWhenInstanceIsNotOpen(String role) {
        if ("inherited".equals(role)) {
            when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("custom-role"));
            var dependency = new Role();
            dependency.setMetadata(RequestIdentity.metadata(AccessControl.CALLSIGN_ADMIN_ROLE));
            when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.just(dependency));
        } else if ("superuser".equals(role)) {
            when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("super-role"));
        }

        assertThat(author.resolve(SCOPE).block()).isEqualTo(UserIdentity.of("alice"));
    }

    @Test
    void resolvesTheNewOwnerAfterSuccessionInsteadOfCachingTheOriginalAuthor() {
        assertThat(author.resolve(SCOPE).block()).isEqualTo(UserIdentity.of("alice"));
        Instant successorCreated = CREATED.plusSeconds(60);
        account("bob", successorCreated);
        when(roles.getRolesByUsername("bob")).thenReturn(Flux.just(AccessControl.CALLSIGN_ADMIN_ROLE));
        bindOwner("bob", successorCreated);

        assertThat(author.resolve(SCOPE).block()).isEqualTo(UserIdentity.of("bob"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-instance", "missing-user", "missing-owner-identity",
        "missing-user-identity", "recreated-superuser", "missing-owner-name"})
    void rejectsMissingOrChangedOwnerIdentityWithAPublicSafeFailure(String condition) {
        switch (condition) {
            case "missing-instance" -> when(client.fetch(CallsignInstance.class, SCOPE)).thenReturn(Mono.empty());
            case "missing-user" -> when(client.fetch(User.class, "alice")).thenReturn(Mono.empty());
            case "missing-owner-identity" -> bindOwner("alice", null);
            case "missing-user-identity" -> owner.getMetadata().setCreationTimestamp(null);
            case "recreated-superuser" -> {
                owner.getMetadata().setCreationTimestamp(CREATED.plusSeconds(1));
                when(roles.getRolesByUsername("alice")).thenReturn(Flux.just("super-role"));
            }
            case "missing-owner-name" -> bindOwner(null, CREATED);
            default -> throw new IllegalArgumentException(condition);
        }

        assertUnavailable();
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "deleted", "missing-spec", "operator", "revoked"})
    void rejectsInactiveOrUnqualifiedOwnerUsingExistingAccessRules(String condition) {
        switch (condition) {
            case "disabled" -> owner.getSpec().setDisabled(true);
            case "deleted" -> owner.getMetadata().setDeletionTimestamp(CREATED.plusSeconds(1));
            case "missing-spec" -> owner.setSpec(null);
            case "operator" -> when(roles.getRolesByUsername("alice"))
                .thenReturn(Flux.just(AccessControl.OPERATOR_ROLE));
            case "revoked" -> when(roles.getRolesByUsername("alice")).thenReturn(Flux.empty());
            default -> throw new IllegalArgumentException(condition);
        }

        assertUnavailable();
    }

    @ParameterizedTest
    @ValueSource(strings = {"instance", "user", "roles", "dependencies"})
    void propagatesLookupFailuresWithoutPretendingTheOwnerIsMissing(String lookup) {
        var failure = new IllegalStateException("lookup failed");
        switch (lookup) {
            case "instance" -> when(client.fetch(CallsignInstance.class, SCOPE)).thenReturn(Mono.error(failure));
            case "user" -> when(client.fetch(User.class, "alice")).thenReturn(Mono.error(failure));
            case "roles" -> when(roles.getRolesByUsername("alice")).thenReturn(Flux.error(failure));
            case "dependencies" -> when(roles.listDependenciesFlux(anySet())).thenReturn(Flux.error(failure));
            default -> throw new IllegalArgumentException(lookup);
        }

        assertThatThrownBy(() -> author.resolve(SCOPE).block()).isSameAs(failure);
    }

    private void assertUnavailable() {
        assertThatThrownBy(() -> author.resolve(SCOPE).block())
            .isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
                assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(failure.getReason()).isEqualTo("实例当前所有者不可作为通知主体，请联系管理员");
            });
    }

    private User account(String username, Instant createdAt) {
        var user = new User();
        user.setMetadata(RequestIdentity.metadata(username));
        user.getMetadata().setCreationTimestamp(createdAt);
        user.setSpec(new User.UserSpec());
        when(client.fetch(User.class, username)).thenReturn(Mono.just(user));
        return user;
    }

    private void bindOwner(String username, Instant createdAt) {
        instance.setSpec(new CallsignInstance.Spec("BI1KBU", username, "default-activity", false, true,
            "creator", CREATED, "manager", CREATED, createdAt, 0));
    }
}
