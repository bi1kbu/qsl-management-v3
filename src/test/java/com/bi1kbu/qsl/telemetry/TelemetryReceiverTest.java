package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class TelemetryReceiverTest {
    @Test void realHttpUsesDedicatedCredentialHeaderAndOnlyTheDeclaredCountsPayload() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var body = new AtomicReference<byte[]>(); var key = new AtomicReference<String>(); var nativeAuth = new AtomicReference<String>();
        var site = UUID.randomUUID().toString(); var registration = UUID.randomUUID().toString(); var reportId = UUID.randomUUID().toString();
        server.createContext("/apis/telemetry.qsl.halo.run/v1alpha1/sites/" + site + "/reports", exchange -> {
            body.set(exchange.getRequestBody().readAllBytes());
            key.set(exchange.getRequestHeaders().getFirst("X-QSL-Telemetry-Key"));
            nativeAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            var bytes = ("{\"siteId\":\"" + site + "\",\"reportId\":\"" + reportId + "\",\"revision\":1,\"accepted\":true}")
                .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var receiver = new TelemetryReceiver(base, true);
            var spec = new TelemetrySettings.Spec(site, registration, "secret", base, "https://site.example", true, true, 1, "admin", Instant.now());
            var credential = new TelemetryCredentials.Credential("secret", site, registration, "A".repeat(43));
            var report = new TelemetryModels.Report(2, reportId, 1, Instant.parse("2026-12-07T12:00:00Z"),
                Instant.parse("2026-12-07T12:00:01Z"), new TelemetryModels.Counts(100, 5, 10, 2, 3, 20, 1), "2.3.37");
            var old = new TelemetryModels.Report(1, reportId, 1, report.startedAt(), report.completedAt(), report.counts(), null);
            assertThatThrownBy(() -> receiver.report(spec, credential, old).block()).isInstanceOf(IllegalArgumentException.class);
            assertThat(body.get()).isNull();
            assertThat(receiver.report(spec, credential, report).block().accepted()).isTrue();
            assertThat(key.get()).isEqualTo(credential.value());
            assertThat(nativeAuth.get()).isNull();
            assertThat(body.get()).containsExactly(TelemetryReportBody.encode(report).getBytes(StandardCharsets.UTF_8));
            var json = JsonMapper.builder().build().readTree(body.get());
            assertThat(json.propertyNames()).containsExactlyInAnyOrder("protocolVersion", "pluginVersion", "reportId",
                "revision", "startedAt", "completedAt", "counts");
            assertThat(json.get("protocolVersion").intValue()).isEqualTo(2);
            assertThat(json.get("pluginVersion").stringValue()).isEqualTo("2.3.37");
            assertThat(json.get("reportId").stringValue()).isEqualTo(reportId);
            assertThat(Instant.parse(json.get("startedAt").stringValue())).isEqualTo(report.startedAt());
            assertThat(Instant.parse(json.get("completedAt").stringValue())).isEqualTo(report.completedAt());
            assertThat(json.get("counts").propertyNames()).containsExactlyInAnyOrder("qsoTotal", "qsoDeleted",
                "paperTotal", "paperDeleted", "paperVoided", "eqslTotal", "eqslVoided");
            assertThat(new String(body.get(), StandardCharsets.UTF_8))
                .doesNotContain("secret", credential.value(), "site.example", "requestBody", "X-QSL-Telemetry-Key");
        } finally { server.stop(0); }
    }

    @Test void registrationUsesProtocolTwoWithoutExposingTheVersionOrLocalConsentMetadata() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var site = UUID.randomUUID().toString();
        var registration = UUID.randomUUID().toString();
        var body = new AtomicReference<String>();
        var method = new AtomicReference<String>();
        server.createContext("/apis/telemetry.qsl.halo.run/v1alpha1/sites/" + site + "/participation", exchange -> {
            method.set(exchange.getRequestMethod());
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = JsonMapper.builder().build().writeValueAsBytes(
                new TelemetryModels.RemoteStatus(site, registration, 1L, "https://site.example", true, true));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var spec = new TelemetrySettings.Spec(site, registration, "secret", base,
                "https://site.example", true, true, 1, "admin", Instant.now());
            var key = new TelemetryCredentials.Credential("secret", site, registration, "A".repeat(43));
            assertThat(new TelemetryReceiver(base, true).participate(spec, key).block().siteId()).isEqualTo(site);
            var json = JsonMapper.builder().build().readTree(body.get());
            assertThat(method.get()).isEqualTo("PUT");
            assertThat(json.get("protocolVersion").intValue()).isEqualTo(2);
            assertThat(json.propertyNames()).containsExactlyInAnyOrder("protocolVersion", "registrationId",
                "revision", "siteUrl", "enabled", "included");
        } finally { server.stop(0); }
    }

    @Test void redirectsAreRejectedWithoutFollowingOrLeakingCredential() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var followed = new AtomicInteger(); var site = UUID.randomUUID().toString();
        server.createContext("/redirected", exchange -> { followed.incrementAndGet(); exchange.sendResponseHeaders(204, -1); exchange.close(); });
        server.createContext("/apis/", exchange -> {
            exchange.getResponseHeaders().add("Location", "/redirected"); exchange.sendResponseHeaders(302, -1); exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var spec = new TelemetrySettings.Spec(site, UUID.randomUUID().toString(), "secret", base,
                "https://site.example", true, true, 1, "admin", Instant.now());
            assertThatThrownBy(() -> new TelemetryReceiver(base, true).status(spec,
                new TelemetryCredentials.Credential("secret", site, spec.registrationId(), "A".repeat(43))).block())
                .isInstanceOf(TelemetryReceiver.RemoteFailure.class)
                .satisfies(error -> assertThat(((TelemetryReceiver.RemoteFailure) error).status()).isEqualTo(302));
            assertThat(followed).hasValue(0);
        } finally { server.stop(0); }
    }

    @ParameterizedTest @ValueSource(strings = {"http://receiver.example", "https://receiver.example/path", "https://user@receiver.example", "https://receiver.example/?token=x", "https://receiver.example/#part"})
    void invalidProductionReceiverConfigurationFailsClosed(String url) {
        assertThatThrownBy(() -> new TelemetryReceiver(url, false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void loopbackHttpRequiresExplicitTestConfiguration() {
        assertThatThrownBy(() -> new TelemetryReceiver("http://127.0.0.1:8090", false)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new TelemetryReceiver("http://127.0.0.1:8090", true).configured()).isTrue();
        assertThat(new TelemetryReceiver("", false).configured()).isFalse();
    }
}
