package com.bi1kbu.qsl.security;

import java.time.Instant;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.extension.ReactiveExtensionClient;

/** Authenticates a normal Halo account without granting any operator or console capability. */
@Component
public class SelfProfileAccounts {
    public record Account(String username, Instant createdAt) { }
    private final ReactiveExtensionClient client;
    public SelfProfileAccounts(ReactiveExtensionClient client) { this.client = client; }

    public Mono<Account> current() {
        return ReactiveSecurityContextHolder.getContext().mapNotNull(context -> context.getAuthentication())
            .filter(authentication -> authentication.isAuthenticated() && !(authentication instanceof AnonymousAuthenticationToken))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")))
            .flatMap(authentication -> find(authentication.getName()));
    }
    public Mono<Account> find(String username) {
        if (username == null || username.isBlank()) { return Mono.error(unavailable()); }
        return client.fetch(User.class, username).filter(user -> user.getMetadata().getDeletionTimestamp() == null
                && user.getMetadata().getCreationTimestamp() != null && user.getSpec() != null && !Boolean.TRUE.equals(user.getSpec().getDisabled()))
            .map(user -> new Account(user.getMetadata().getName(), user.getMetadata().getCreationTimestamp()))
            .switchIfEmpty(Mono.error(unavailable()));
    }
    public Mono<Account> require(Account expected) {
        if (expected == null || expected.createdAt() == null) { return Mono.error(unavailable()); }
        return find(expected.username()).filter(current -> Objects.equals(current.createdAt(), expected.createdAt()))
            .switchIfEmpty(Mono.error(unavailable()));
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "账号已停用、删除或身份改变，请重新登录或联系管理员");
    }
}
