package com.bi1kbu.qsl.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class BackupMaintenanceFilterTest {
    private final QslMaintenance maintenance = new QslMaintenance();
    private final BackupMaintenanceFilter filter = new BackupMaintenanceFilter(maintenance);

    @ParameterizedTest
    @ValueSource(strings = {"/apis/console.api.qsl.halo.run/v1alpha1/instances",
        "/apis/api.qsl.halo.run/v1alpha1/receipts/token",
        "/apis/console.api.qsl.halo.run/v1alpha1/instances/backups",
        "/apis/console.api.qsl.halo.run/v1alpha1/instances/backups/qsos",
        "/apis/api.qsl.halo.run/v1alpha1/backups",
        "/apis/api.qsl.halo.run/v1alpha1/v2-migration",
        "/apis/console.api.qsl.halo.run/v1alpha1/instances/v2-migration"})
    void maintenanceRejectsControlledActionsWithAnUncacheableClearResponse(String path) {
        maintenance.begin("backup").block();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(path));
        var called = new AtomicBoolean();

        filter.filter(exchange, next -> Mono.fromRunnable(() -> called.set(true))).block();

        assertThat(called).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exchange.getResponse().getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(exchange.getResponse().getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("QSL 正在维护");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/apis/console.api.qsl.halo.run/v1alpha1/backups",
        "/apis/console.api.qsl.halo.run/v1alpha1/backups/job/resume",
        "/apis/console.api.qsl.halo.run/v1alpha1/%62ackups/job",
        "/apis/console.api.qsl.halo.run/v1alpha1/v2-migration",
        "/apis/console.api.qsl.halo.run/v1alpha1/v2-migration/job/continue",
        "/apis/api.console.halo.run/v1alpha1/users",
        "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/qsos"})
    void backupControlAndUnrelatedHaloRequestsKeepTheirOwnAuthorization(String path) {
        maintenance.begin("backup").block();
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET, URI.create(path)));
        var called = new AtomicBoolean();
        assertThat(exchange.getRequest().getURI().getRawPath()).isEqualTo(path);

        filter.filter(exchange, next -> Mono.fromRunnable(() -> called.set(true))).block();

        assertThat(called).isTrue();
    }

    @Test
    void doubleEncodedBackupNameIsAnOrdinaryBusinessPath() {
        maintenance.begin("backup").block();
        var path = "/apis/console.api.qsl.halo.run/v1alpha1/%2562ackups/job";
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET, URI.create(path)));
        var called = new AtomicBoolean();

        filter.filter(exchange, next -> Mono.fromRunnable(() -> called.set(true))).block();

        assertThat(called).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void drainWaitsForTheTrailingAuditOfAnAlreadyAdmittedHttpAction() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(
            "/apis/console.api.qsl.halo.run/v1alpha1/instances/one/qsos"));
        var business = Sinks.<Void>one();
        var audit = Sinks.<Void>one();
        var request = filter.filter(exchange, next -> business.asMono().then(Mono.defer(
            () -> maintenance.run(audit::asMono)))).toFuture();
        var drain = maintenance.begin("backup").toFuture();

        business.tryEmitEmpty();
        assertThat(drain).isNotDone();
        audit.tryEmitEmpty();

        assertThat(request).isCompleted();
        assertThat(drain).isCompleted();
    }

    @Test
    void downstreamServiceFailureIsNotRelabelledAsMaintenance() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get(
            "/apis/console.api.qsl.halo.run/v1alpha1/instances"));
        var failure = new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "审计写入失败");

        assertThatThrownBy(() -> filter.filter(exchange, next -> Mono.error(failure)).block()).isSameAs(failure);

        assertThat(exchange.getResponse().getHeaders().getCacheControl()).isNull();
    }
}
