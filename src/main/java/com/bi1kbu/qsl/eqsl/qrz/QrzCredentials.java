package com.bi1kbu.qsl.eqsl.qrz;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

/** One immutable Secret contains one complete credential; only QSL's settings reference activates it. */
@Component
public class QrzCredentials {
    private static final String PREFIX = "qsl-eqsl-qrz-";
    private final ReactiveExtensionClient client;

    public QrzCredentials(ReactiveExtensionClient client) { this.client = client; }

    Mono<String> create(String scope, QrzSettingsModels.Method method, String username, String value) {
        var secret = new Secret();
        secret.setMetadata(RequestIdentity.metadata(PREFIX + UUID.randomUUID()));
        secret.setType(Secret.SECRET_TYPE_OPAQUE);
        secret.setStringData(Map.of("callsignId", scope, "method", method.name(),
            "username", username == null ? "" : username, "value", value));
        return client.create(secret).map(saved -> saved.getMetadata().getName())
            .onErrorMap(error -> unavailable("QRZ凭据保存失败，请重新读取配置后重试"));
    }

    Mono<Credential> find(String scope, QrzSettingsModels.Method method, String reference) {
        if (reference == null) { return Mono.empty(); }
        if (!reference.startsWith(PREFIX)) { return Mono.error(unavailable("QRZ凭据引用无效，请重新配置")); }
        return client.fetch(Secret.class, reference).map(secret -> {
            if (secret.getMetadata().getDeletionTimestamp() != null
                || !scope.equals(value(secret, "callsignId")) || !method.name().equals(value(secret, "method"))) {
                throw unavailable("QRZ凭据归属或读取方式不一致，请重新配置");
            }
            String username = value(secret, "username");
            String value = value(secret, "value");
            if (method == QrzSettingsModels.Method.XML) { validateXml(username, value); }
            else { validateCookie(value); }
            return new Credential(reference, username, value);
        }).onErrorMap(error -> unavailable("QRZ凭据无法读取，请重新配置"));
    }

    Mono<Void> delete(String scope, String reference) {
        if (!reference.startsWith(PREFIX)) { return Mono.error(unavailable("旧QRZ凭据引用无效，请核对配置")); }
        return client.fetch(Secret.class, reference).flatMap(secret -> {
            if (!scope.equals(value(secret, "callsignId"))) { return Mono.error(unavailable("旧QRZ凭据归属不一致")); }
            return secret.getMetadata().getDeletionTimestamp() == null ? client.delete(secret).then() : Mono.empty();
        }).onErrorMap(error -> unavailable("旧QRZ凭据清理失败，请重试配置补记"));
    }

    static void validateXml(String username, String password) {
        if (username == null || !username.matches("[A-Za-z0-9/_.-]{1,128}")) {
            throw InputText.invalid("QRZ登录名须为1至128位字母、数字或 / _ . -");
        }
        if (password == null || password.isEmpty() || password.length() > 1024
            || password.codePoints().anyMatch(Character::isISOControl)
            || !StandardCharsets.UTF_8.newEncoder().canEncode(password)) {
            throw InputText.invalid("QRZ密码须为1至1024个字符且不能含控制字符");
        }
    }

    static void validateCookie(String cookie) {
        if (cookie == null || cookie.isBlank() || cookie.length() > 16_384
            || cookie.chars().anyMatch(c -> c < 0x20 || c > 0x7e)
            || !cookie.contains("=")) {
            throw InputText.invalid("QRZ Cookie须为不超过16384字符的单行Cookie请求头值");
        }
        for (String pair : cookie.split(";", -1)) {
            int equals = pair.indexOf('=');
            if (equals < 1 || !pair.substring(0, equals).strip().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw InputText.invalid("QRZ Cookie须为名称=值的请求头值，不包含Cookie:前缀或Set-Cookie属性");
            }
        }
    }

    private static String value(Secret secret, String key) {
        if (secret.getStringData() != null && secret.getStringData().containsKey(key)) {
            return secret.getStringData().get(key);
        }
        byte[] bytes = secret.getData() == null ? null : secret.getData().get(key);
        if (bytes == null) { return null; }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException error) {
            throw unavailable("QRZ凭据字符编码无效，请重新配置");
        }
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }

    static final class Credential {
        final String reference;
        final String username;
        final String value;
        Credential(String reference, String username, String value) {
            this.reference = reference; this.username = username; this.value = value;
        }
    }
}
