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
import reactor.core.publisher.Mono;

class StorageWriteGuardTest {
    private final StorageWriteGuard guard = new StorageWriteGuard();

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void rejectsDirectStorageWritesRegardlessOfIdentity(String method) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest
            .method(HttpMethod.valueOf(method), "/apis/qsl.halo.run/v1alpha1/qsos/test").build());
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
        "/apis/qsl.halo.run/v1alpha1/cards",
        "/apis/qsl.halo.run/v1alpha1/cards/card-id",
        "/apis/qsl.halo.run/v1alpha1/cards?watch=true",
        "/apis/qsl.halo.run/v1alpha1/parcels",
        "/apis/qsl.halo.run/v1alpha1/parcels/parcel-id",
        "/apis/qsl.halo.run/v1alpha1/parcels?watch=true"
    })
    void completeCardStorageReadsCannotBypassAudit(String path) {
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
    void keepsControlledApiWritesAndRbacProtectedReads() {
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
            .get("/apis/qsl.halo.run/v1alpha1/qsos"));
        guard.filter(read, next -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isTrue();
    }
}
