package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Mono;

class StorageWriteGuardTest {
    private final StorageWriteGuard guard = new StorageWriteGuard();

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void rejectsDirectStorageWritesRegardlessOfIdentity(String method) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest
            .method(HttpMethod.valueOf(method), "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/qsos/test").build());
        var called = new AtomicBoolean();
        guard.filter(exchange, next -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(called).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/callsigninstances",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/applicationsitesettings",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/applicationsitesettings/application-site-settings",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/callsigngrants/grant-id",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/qsos?watch=true",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/auditdays",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/carddesigns",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/cardbatches",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/cards",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/cards/card-id",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/cards?watch=true",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/parcels",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/parcels/parcel-id",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/parcels?watch=true",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/papermailnotices",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/papermailsettings",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/papermailsitesettings"
    })
    void allPrivateStorageReadsCannotBypassControlledBusiness(String path) {
        for (HttpMethod method : new HttpMethod[] {HttpMethod.GET, HttpMethod.HEAD}) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(method, path).build());
            var called = new AtomicBoolean();
            guard.filter(exchange, next -> {
                called.set(true);
                return Mono.empty();
            }).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(called).isFalse();
        }
    }

    @Test
    void superuserCannotBypassStorageIsolation() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest
            .get("/apis/qsl-management-v3.bi1kbu.com/v1alpha1/callsigngrants"));
        var authentication = new UsernamePasswordAuthenticationToken("site-admin", null,
            java.util.List.of(new SimpleGrantedAuthority("super-role")));
        var called = new AtomicBoolean();
        guard.filter(exchange, next -> {
            called.set(true);
            return Mono.empty();
        }).contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)).block();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(called).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"})
    void legacySourceCannotBypassMigrationEvenForSuperuser(String method) {
        for (String suffix : new String[] {"", "/source-card", "?watch=true"}) {
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(
                HttpMethod.valueOf(method),
                "/apis/qsl-management.bi1kbu.com/v1alpha1/card-records" + suffix).build());
            var authentication = new UsernamePasswordAuthenticationToken("site-admin", null,
                java.util.List.of(new SimpleGrantedAuthority("super-role")));
            var called = new AtomicBoolean();
            guard.filter(exchange, next -> {
                called.set(true);
                return Mono.empty();
            }).contextWrite(ReactiveSecurityContextHolder.withAuthentication(authentication)).block();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(called).isFalse();
        }
    }

    @Test
    void legacyProtectionDoesNotMatchOtherGroupsOrBlockOptions() {
        for (String path : new String[] {
            "/apis/console.api.qsl.halo.run/v1alpha1/migrations/v2",
            "/apis/qsl-management.bi1kbu.com.example/v1alpha1/records",
            "/apis/storage.halo.run/v1alpha1/attachments"
        }) {
            var called = new AtomicBoolean();
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
            guard.filter(exchange, next -> {
                called.set(true);
                return Mono.empty();
            }).block();
            assertThat(called).isTrue();
        }
        var called = new AtomicBoolean();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.OPTIONS,
            "/apis/qsl-management.bi1kbu.com/v1alpha1/card-records").build());
        guard.filter(exchange, next -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isTrue();
    }

    @Test
    void keepsControlledApiAndStorageOptions() {
        var called = new AtomicBoolean();
        var custom = MockServerWebExchange.from(MockServerHttpRequest
            .post("/apis/console.api.qsl.halo.run/v1alpha1/instances"));
        guard.filter(custom, next -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isTrue();
        called.set(false);
        var read = MockServerWebExchange.from(MockServerHttpRequest
            .method(HttpMethod.OPTIONS, "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/qsos").build());
        guard.filter(read, next -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isTrue();
    }
}
