package com.bi1kbu.qsl.application;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Read-only adapter for Halo 2.23.2's notifier configuration; no SMTP connection or test message. */
@Component
public class ApplicationEmailConfiguration {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;

    public ApplicationEmailConfiguration(ReactiveExtensionClient client) { this.client = client; }

    public Mono<Void> requireReady() {
        // Halo's DefaultNotifierConfigStore owns these storage names; keep that dependency here.
        return Mono.defer(() -> client.fetch(Secret.class, "notifier-setting-secret")
            .switchIfEmpty(Mono.error(unavailable()))
            .flatMap(secret -> {
                String text = secret.getStringData() == null ? null
                    : secret.getStringData().get("default-email-notifier.json");
                if (text == null) { return Mono.error(unavailable()); }
                JsonNode sender = JSON.readTree(text).path("sender");
                JsonNode port = sender.path("port");
                String encryption = text(sender, "encryption");
                String senderAddress = text(sender, "sender");
                if (senderAddress == null) { senderAddress = text(sender, "username"); }
                if (!sender.path("enable").isBoolean() || !sender.path("enable").booleanValue()
                    || text(sender, "host") == null || text(sender, "username") == null
                    || text(sender, "password") == null || !validPort(port)
                    || !("SSL".equals(encryption) || "TLS".equals(encryption) || "NONE".equals(encryption))
                    || senderAddress == null || !senderAddress.matches("(?U)[^\\s@]+@[^\\s@]+")) {
                    return Mono.error(unavailable());
                }
                return Mono.<Void>empty();
            }))
            // Parser errors may include the input (including credentials); never retain that cause.
            .onErrorMap(error -> unavailable());
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node.path(key);
        return value.isTextual() && !value.stringValue().isBlank() ? value.stringValue() : null;
    }

    private static boolean validPort(JsonNode port) {
        // Halo 2.23.2's own notification setting uses a text input for this Integer field.
        int value;
        if (port.isIntegralNumber() && port.canConvertToInt()) {
            value = port.intValue();
        } else if (port.isTextual() && port.stringValue().strip().matches("[0-9]+")) {
            try { value = Integer.parseInt(port.stringValue().strip()); }
            catch (NumberFormatException error) { return false; }
        } else { return false; }
        return value >= 1 && value <= 65535;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "Halo邮件通知尚未启用或配置不完整，请先检查系统通知中的邮件发件配置");
    }
}
