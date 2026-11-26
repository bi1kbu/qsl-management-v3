package com.bi1kbu.qsl.eqsl.mail;

import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.util.Properties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Read-only mapping of Halo's SMTP settings; never serializes or logs credentials. */
public final class EqslMailConfiguration {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ReactiveExtensionClient client;

    public EqslMailConfiguration(ReactiveExtensionClient client) { this.client = client; }

    public Mono<Configuration> load() {
        // Halo v2.23.2 and v2.27.2: DefaultNotifierConfigStore and EmailSenderHelper.EmailSenderConfig.
        // https://github.com/halo-dev/halo/blob/v2.27.2/application/src/main/java/run/halo/app/notification/DefaultNotifierConfigStore.java
        // https://github.com/halo-dev/halo/blob/v2.23.2/application/src/main/java/run/halo/app/notification/EmailSenderHelper.java
        return Mono.defer(() -> client.fetch(Secret.class, "notifier-setting-secret")
            .switchIfEmpty(Mono.error(unavailable()))
            .map(secret -> {
                String raw = secret.getStringData() == null ? null : secret.getStringData().get("default-email-notifier.json");
                if (raw == null) { throw unavailable(); }
                return parse(JSON.readTree(raw).path("sender"));
            }))
            // Parser and storage exceptions can retain the raw secret. Keep no cause or suppressed exception.
            .onErrorMap(error -> unavailable());
    }

    private static Configuration parse(JsonNode sender) {
        if (!sender.path("enable").isBoolean() || !sender.path("enable").booleanValue()) { throw unavailable(); }
        String host = required(sender, "host"), username = required(sender, "username"), password = required(sender, "password");
        if (host.codePoints().anyMatch(point -> Character.isWhitespace(point) || Character.isISOControl(point))
            || host.contains("/") || host.contains("\\")) { throw unavailable(); }
        String encryption = required(sender, "encryption");
        if (!encryption.equals("SSL") && !encryption.equals("TLS") && !encryption.equals("NONE")) { throw unavailable(); }
        // Halo falls back to username independently for both address and display name; do not invent a site name.
        String from = optional(sender, "sender");
        if (from == null) { from = username; }
        String display = optional(sender, "displayName");
        if (display == null) { display = username; }
        if (display.codePoints().anyMatch(Character::isISOControl)) { throw unavailable(); }
        mailbox(from);
        return new Configuration(host, port(sender.path("port")), username, password, encryption, from, display);
    }

    private static String required(JsonNode node, String key) {
        String value = optional(node, key);
        if (value == null) { throw unavailable(); }
        return value;
    }

    private static String optional(JsonNode node, String key) {
        JsonNode value = node.path(key);
        if (value.isMissingNode() || value.isNull()) { return null; }
        if (!value.isTextual()) { throw unavailable(); }
        return value.stringValue().isBlank() ? null : value.stringValue();
    }

    private static int port(JsonNode node) {
        int port;
        if (node.isIntegralNumber() && node.canConvertToInt()) { port = node.intValue(); }
        else if (node.isTextual() && node.stringValue().strip().matches("[0-9]+")) {
            try { port = Integer.parseInt(node.stringValue().strip()); }
            catch (NumberFormatException error) { throw unavailable(); }
        } else { throw unavailable(); }
        if (port < 1 || port > 65535) { throw unavailable(); }
        return port;
    }

    private static void mailbox(String value) {
        if (value.codePoints().anyMatch(Character::isISOControl)) { throw unavailable(); }
        try {
            InternetAddress[] parsed = InternetAddress.parse(value, true);
            if (parsed.length != 1 || parsed[0].isGroup() || parsed[0].getPersonal() != null
                || !value.equals(parsed[0].getAddress())) { throw unavailable(); }
            parsed[0].validate();
        } catch (AddressException error) { throw unavailable(); }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "Halo邮件通知尚未启用或配置不完整，请先检查系统通知中的邮件发件配置");
    }

    /** Opaque per-attempt configuration: deliberately not a record or an HTTP DTO. */
    public static final class Configuration {
        private final String host;
        private final int port;
        private final String username;
        private final String password;
        private final String encryption;
        private final String senderAddress;
        private final String displayName;

        private Configuration(String host, int port, String username, String password, String encryption,
                              String senderAddress, String displayName) {
            this.host = host; this.port = port; this.username = username; this.password = password;
            this.encryption = encryption; this.senderAddress = senderAddress; this.displayName = displayName;
        }

        String host() { return host; }
        int port() { return port; }
        String username() { return username; }
        String password() { return password; }
        public String senderAddress() { return senderAddress; }
        public String displayName() { return displayName; }

        Session session() {
            var properties = new Properties();
            properties.setProperty("mail.transport.protocol", "smtp");
            properties.setProperty("mail.smtp.auth", "true");
            properties.setProperty("mail.smtp.ssl.enable", Boolean.toString(encryption.equals("SSL")));
            properties.setProperty("mail.smtp.starttls.enable", Boolean.toString(encryption.equals("TLS")));
            // Intentional stricter TLS behavior than Halo's helper: never silently downgrade a TLS selection.
            properties.setProperty("mail.smtp.starttls.required", Boolean.toString(encryption.equals("TLS")));
            properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
            properties.setProperty("mail.smtp.connectiontimeout", "10000");
            properties.setProperty("mail.smtp.timeout", "30000");
            properties.setProperty("mail.smtp.writetimeout", "30000");
            properties.setProperty("mail.smtp.quitwait", "false");
            properties.setProperty("mail.smtp.sendpartial", "false");
            properties.setProperty("mail.smtp.reportsuccess", "false");
            properties.setProperty("mail.smtp.chunksize", "-1");
            properties.setProperty("mail.smtp.allow8bitmime", "false");
            properties.setProperty("mail.debug", "false");
            properties.setProperty("mail.debug.auth", "false");
            properties.setProperty("mail.debug.auth.username", "false");
            properties.setProperty("mail.debug.auth.password", "false");
            return Session.getInstance(properties);
        }

        @Override public String toString() { return "EqslMailConfiguration[redacted]"; }
    }
}
