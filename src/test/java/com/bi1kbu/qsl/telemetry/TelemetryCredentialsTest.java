package com.bi1kbu.qsl.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

class TelemetryCredentialsTest {
    @Test void credentialIsPersistedOnlyInSecretAndRequiresMatchingIdentity() {
        var client = mock(ReactiveExtensionClient.class);
        var stored = new AtomicReference<Secret>();
        when(client.create(any(Secret.class))).thenAnswer(call -> Mono.fromSupplier(() -> {
            Secret secret = call.getArgument(0); stored.set(secret); return secret;
        }));
        when(client.fetch(eq(Secret.class), anyString())).thenAnswer(call -> Mono.justOrEmpty(stored.get()));
        var credentials = new TelemetryCredentials(client);
        var site = UUID.randomUUID().toString(); var registration = UUID.randomUUID().toString();
        var created = credentials.create(site, registration).block();
        assertThat(created.value()).hasSize(43);
        assertThat(created.toString()).doesNotContain(created.value());
        assertThat(credentials.find(site, registration, created.reference()).block()).isEqualTo(created);
        assertThatThrownBy(() -> credentials.find(UUID.randomUUID().toString(), registration, created.reference()).block())
            .isInstanceOf(ResponseStatusException.class);
        stored.get().setStringData(Map.of("siteId", site, "registrationId", registration, "value", "invalid"));
        assertThatThrownBy(() -> credentials.find(site, registration, created.reference()).block())
            .isInstanceOf(ResponseStatusException.class);
    }

    @ParameterizedTest @NullAndEmptySource @ValueSource(strings = {"short", "a\r\nb", "!"})
    void rejectsMalformedTokens(String token) {
        assertThatThrownBy(() -> TelemetryCredentials.validateValue(token)).isInstanceOf(ResponseStatusException.class);
    }

    @Test void failedCredentialSaveNeverReturnsUsableIdentity() {
        var client = mock(ReactiveExtensionClient.class);
        when(client.create(any(Secret.class))).thenReturn(Mono.error(new IllegalStateException("write failed")));
        assertThatThrownBy(() -> new TelemetryCredentials(client).create("site", "registration").block())
            .isInstanceOf(IllegalStateException.class).hasMessage("write failed");
    }
}
