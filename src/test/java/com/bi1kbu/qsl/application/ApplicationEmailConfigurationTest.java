package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import tools.jackson.databind.json.JsonMapper;

class ApplicationEmailConfigurationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final ApplicationEmailConfiguration configuration = new ApplicationEmailConfiguration(client);

    @ParameterizedTest
    @ValueSource(strings = {"SSL", "TLS", "NONE"})
    void readsTheHalo2232SenderConfigurationWithoutConnectingOrChangingIt(String encryption) {
        var sender = ready();
        sender.put("encryption", encryption);
        configured(sender);

        configuration.requireReady().block();

        verify(client).fetch(Secret.class, "notifier-setting-secret");
        verify(client, never()).create(any());
        verify(client, never()).update(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"enable", "host", "username", "password", "port", "encryption"})
    void missingRequiredSenderFieldsNeverCountAsReady(String field) {
        var sender = ready();
        sender.remove(field);
        configured(sender);
        unavailable();
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "text-enable", "text-port", "fractional-port", "zero-port", "large-port", "bad-encryption", "bad-from"})
    void rejectsDisabledOrMalformedConfiguration(String error) {
        var sender = ready();
        switch (error) {
            case "disabled" -> sender.put("enable", false);
            case "text-enable" -> sender.put("enable", "true");
            case "text-port" -> sender.put("port", "465a");
            case "fractional-port" -> sender.put("port", 465.5);
            case "zero-port" -> sender.put("port", 0);
            case "large-port" -> sender.put("port", 65536);
            case "bad-encryption" -> sender.put("encryption", "UNKNOWN");
            case "bad-from" -> sender.put("sender", "invalid");
        }
        configured(sender);
        unavailable();
    }

    @Test
    void supportsAnExplicitSenderWhenTheSmtpUsernameIsNotAnEmail() {
        var sender = ready();
        sender.put("username", "smtp-account");
        sender.put("sender", "sender@example.invalid");
        configured(sender);
        configuration.requireReady().block();
    }

    @ParameterizedTest
    @ValueSource(strings = {"25", "465", "587", "65535"})
    void acceptsDecimalPortStringsProducedByHalosOwnTextInput(String port) {
        var sender = ready();
        sender.put("port", port);
        configured(sender);
        configuration.requireReady().block();
    }

    @Test
    void missingUnreadableAndMalformedSecretsStayUnavailableWithoutExposingInput() {
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.empty());
        unavailable();
        when(client.fetch(Secret.class, "notifier-setting-secret"))
            .thenReturn(Mono.error(new IllegalStateException("SYNTHETIC_SECRET_VALUE")));
        unavailable();
        var secret = new Secret();
        secret.setStringData(Map.of("default-email-notifier.json", "{SYNTHETIC_SECRET_VALUE"));
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.just(secret));
        unavailable();
    }

    @Test
    void rechecksCurrentConfigurationInsteadOfCachingAnOldSuccessfulCheck() {
        configured(ready());
        configuration.requireReady().block();
        var disabled = ready();
        disabled.put("enable", false);
        configured(disabled);
        unavailable();
    }

    private void configured(Map<String, Object> sender) {
        var secret = new Secret();
        secret.setStringData(Map.of("default-email-notifier.json", JSON.writeValueAsString(Map.of("sender", sender))));
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.just(secret));
    }

    private static Map<String, Object> ready() {
        return new LinkedHashMap<>(Map.of("enable", true, "host", "smtp.example.invalid", "port", 465,
            "username", "sender@example.invalid", "password", "SYNTHETIC_SECRET_VALUE", "encryption", "SSL"));
    }

    private void unavailable() {
        assertThatThrownBy(() -> configuration.requireReady().block()).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(503);
            assertThat(error.getMessage()).doesNotContain("SYNTHETIC_SECRET_VALUE", "smtp.example.invalid", "sender@example.invalid");
            assertThat(error.getCause()).isNull();
        });
    }
}
