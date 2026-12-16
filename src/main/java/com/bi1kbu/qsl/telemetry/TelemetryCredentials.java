package com.bi1kbu.qsl.telemetry;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

@Component
public class TelemetryCredentials {
    public static final String PREFIX = "qsl-telemetry-";
    private final ReactiveExtensionClient client;
    public TelemetryCredentials(ReactiveExtensionClient client) { this.client = client; }

    public record Credential(String reference, String siteId, String registrationId, String value) {
        @Override public String toString() { return "Telemetry credential [redacted]"; }
    }

    public Mono<Credential> create(String siteId, String registrationId) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        var credential = new Credential(PREFIX + UUID.randomUUID(), siteId, registrationId,
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
        var secret = new Secret();
        secret.setMetadata(RequestIdentity.metadata(credential.reference()));
        secret.setType(Secret.SECRET_TYPE_OPAQUE);
        secret.setStringData(Map.of("siteId", siteId, "registrationId", registrationId, "value", credential.value()));
        return client.create(secret).thenReturn(credential);
    }

    public Mono<Credential> find(String siteId, String registrationId, String reference) {
        return Mono.defer(() -> {
            validateReference(reference);
            return client.fetch(Secret.class, reference)
                .switchIfEmpty(Mono.error(unavailable("统计身份凭据不存在，请核对备份或联系维护者")))
                .map(secret -> {
                    if (secret.getMetadata().getDeletionTimestamp() != null
                        || !Secret.SECRET_TYPE_OPAQUE.equals(secret.getType())
                        || !siteId.equals(secretValue(secret, "siteId"))
                        || !registrationId.equals(secretValue(secret, "registrationId"))) {
                        throw unavailable("统计身份与凭据不匹配，无法继续上报");
                    }
                    var token = secretValue(secret, "value");
                    validateValue(token);
                    return new Credential(reference, siteId, registrationId, token);
                });
        });
    }

    public static void validateReference(String reference) {
        if (reference == null || !reference.startsWith(PREFIX)) { throw unavailable("统计凭据引用无效"); }
        try {
            if (!UUID.fromString(reference.substring(PREFIX.length())).toString()
                .equals(reference.substring(PREFIX.length()))) { throw new IllegalArgumentException(); }
        } catch (IllegalArgumentException error) { throw unavailable("统计凭据引用无效"); }
    }

    public static void validateValue(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")
            || Base64.getUrlDecoder().decode(token).length != 32
            || !Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(token)).equals(token)) {
            throw unavailable("统计凭据无效");
        }
    }

    public static String secretValue(Secret secret, String key) {
        if (secret.getStringData() != null && secret.getStringData().containsKey(key)) {
            return secret.getStringData().get(key);
        }
        var bytes = secret.getData() == null ? null : secret.getData().get(key);
        if (bytes == null) { return null; }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException error) { throw unavailable("统计凭据编码无效"); }
    }

    private static ResponseStatusException unavailable(String reason) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, reason);
    }
}
