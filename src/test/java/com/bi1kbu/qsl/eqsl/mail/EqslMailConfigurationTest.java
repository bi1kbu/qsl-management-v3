package com.bi1kbu.qsl.eqsl.mail;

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

class EqslMailConfigurationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final EqslMailConfiguration source = new EqslMailConfiguration(client);

    @ParameterizedTest
    @ValueSource(strings = {"SSL", "TLS", "NONE"})
    void mapsHalo2232And2272SecretWithoutConnectingOrChangingCredentials(String encryption) {
        var fields = fields(); fields.put("encryption", encryption); fields.put("port", " 587 ");
        fields.put("sender", "station@example.invalid"); fields.put("displayName", "中文电台");
        fields.put("username", "account-login"); fields.put("password", "  SYNTHETIC_SECRET_VALUE  ");
        configured(fields);
        var config = source.load().block();
        assertThat(config.host()).isEqualTo("smtp.example.invalid");
        assertThat(config.port()).isEqualTo(587);
        assertThat(config.username()).isEqualTo("account-login");
        assertThat(config.password()).isEqualTo("  SYNTHETIC_SECRET_VALUE  ");
        assertThat(config.senderAddress()).isEqualTo("station@example.invalid");
        assertThat(config.displayName()).isEqualTo("中文电台");
        var session = config.session();
        assertThat(session.getProperty("mail.smtp.ssl.enable")).isEqualTo(Boolean.toString(encryption.equals("SSL")));
        assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo(Boolean.toString(encryption.equals("TLS")));
        assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo(Boolean.toString(encryption.equals("TLS")));
        assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
        assertThat(session.getProperty("mail.smtp.connectiontimeout")).isEqualTo("10000");
        assertThat(session.getProperty("mail.smtp.timeout")).isEqualTo("30000");
        assertThat(session.getProperty("mail.smtp.writetimeout")).isEqualTo("30000");
        assertThat(session.getProperty("mail.smtp.quitwait")).isEqualTo("false");
        assertThat(session.getProperty("mail.smtp.sendpartial")).isEqualTo("false");
        assertThat(session.getProperty("mail.smtp.reportsuccess")).isEqualTo("false");
        assertThat(session.getProperty("mail.smtp.chunksize")).isEqualTo("-1");
        assertThat(session.getDebug()).isFalse();
        assertThat(session.getProperties().toString()).doesNotContain("SYNTHETIC_SECRET_VALUE", "account-login", "example.invalid");
        assertThat(config.toString()).isEqualTo("EqslMailConfiguration[redacted]");
        verify(client, never()).create(any()); verify(client, never()).update(any());
    }

    @Test
    void senderAndDisplayNameIndependentlyFallBackToSystemUsername() {
        configured(fields());
        var config = source.load().block();
        assertThat(config.senderAddress()).isEqualTo("account@example.invalid");
        assertThat(config.displayName()).isEqualTo("account@example.invalid");
        var fields = fields(); fields.put("sender", "from@example.invalid"); fields.put("displayName", " "); configured(fields);
        config = source.load().block();
        assertThat(config.senderAddress()).isEqualTo("from@example.invalid");
        assertThat(config.displayName()).isEqualTo("account@example.invalid");
    }

    @Test
    void everySubscriptionRechecksCurrentSettingsRatherThanCachingSecrets() {
        configured(fields());
        var load = source.load();
        assertThat(load.block()).isNotNull();
        var changed = fields(); changed.put("enable", false); configured(changed);
        unavailable(() -> load.block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"enable", "host", "port", "username", "password", "encryption"})
    void missingRequiredFieldsFailClosed(String missing) {
        var fields = fields(); fields.remove(missing); configured(fields);
        unavailable(() -> source.load().block());
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "text-enable", "fraction-port", "zero-port", "overflow-port", "nondecimal-port",
        "host-url", "host-whitespace", "unknown-encryption", "multiple-senders", "sender-header", "display-header", "numeric-display"})
    void malformedSystemSettingsNeverReachASession(String invalid) {
        var fields = fields();
        switch (invalid) {
            case "disabled" -> fields.put("enable", false);
            case "text-enable" -> fields.put("enable", "true");
            case "fraction-port" -> fields.put("port", 587.5);
            case "zero-port" -> fields.put("port", 0);
            case "overflow-port" -> fields.put("port", "999999999999999999");
            case "nondecimal-port" -> fields.put("port", "0x24b");
            case "host-url" -> fields.put("host", "https://smtp.example.invalid");
            case "host-whitespace" -> fields.put("host", "smtp.example.invalid\r\nsecret");
            case "unknown-encryption" -> fields.put("encryption", "AUTO");
            case "multiple-senders" -> fields.put("sender", "a@example.invalid,b@example.invalid");
            case "sender-header" -> fields.put("sender", "a@example.invalid\r\nBcc: private@example.invalid");
            case "display-header" -> fields.put("displayName", "Station\r\nBcc: private@example.invalid");
            case "numeric-display" -> fields.put("displayName", 123);
            default -> throw new IllegalArgumentException("Unexpected test case");
        }
        configured(fields); unavailable(() -> source.load().block());
    }

    @Test
    void missingMalformedAndUnreadableSecretsExposeNoCauseOrSensitiveValue() {
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.empty());
        unavailable(() -> source.load().block());
        var secret = new Secret(); secret.setStringData(Map.of("default-email-notifier.json", "{SYNTHETIC_SECRET_VALUE"));
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.just(secret));
        unavailable(() -> source.load().block());
        when(client.fetch(Secret.class, "notifier-setting-secret"))
            .thenReturn(Mono.error(new IllegalStateException("SYNTHETIC_SECRET_VALUE account@example.invalid")));
        unavailable(() -> source.load().block());
    }

    @Test
    void lockedRuntimeCanLoadAngusSmtpWithoutOpeningAConnection() throws Exception {
        configured(fields());
        var config = source.load().block();
        var transport = config.session().getTransport("smtp");
        try {
            assertThat(transport.getClass().getName()).isEqualTo("org.eclipse.angus.mail.smtp.SMTPTransport");
            assertThat(transport.isConnected()).isFalse();
            Class<?> reply = Class.forName("org.eclipse.angus.mail.smtp.SMTPSendFailedException");
            assertThat(reply.getMethod("getReturnCode").getReturnType()).isEqualTo(int.class);
            assertThat(reply.getMethod("getCommand").getReturnType()).isEqualTo(String.class);
        } finally { transport.close(); }
    }

    private void configured(Map<String, Object> fields) {
        var secret = new Secret(); secret.setStringData(Map.of("default-email-notifier.json", JSON.writeValueAsString(Map.of("sender", fields))));
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.just(secret));
    }
    static Map<String, Object> fields() {
        return new LinkedHashMap<>(Map.of("enable", true, "host", "smtp.example.invalid", "port", 465,
            "username", "account@example.invalid", "password", "SYNTHETIC_SECRET_VALUE", "encryption", "SSL"));
    }
    private static void unavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(ResponseStatusException.class, error -> {
            assertThat(error.getStatusCode().value()).isEqualTo(503);
            assertThat(error.getMessage()).doesNotContain("SYNTHETIC_SECRET_VALUE", "example.invalid");
            assertThat(error.getCause()).isNull();
        });
    }
}
