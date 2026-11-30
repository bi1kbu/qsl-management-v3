package com.bi1kbu.qsl.eqsl.qrz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;

class QrzCredentialsTest {
    @Test
    void legalBoundariesAndSensitiveToStringPreserveInputWithoutExposingIt() {
        assertThatCode(() -> QrzCredentials.validateXml("A".repeat(128), "密".repeat(1024))).doesNotThrowAnyException();
        assertThatCode(() -> QrzCredentials.validateXml("AA1AA", " password ")).doesNotThrowAnyException();
        assertThatCode(() -> QrzCredentials.validateCookie("a=" + "x".repeat(16_382))).doesNotThrowAnyException();
        assertThatCode(() -> QrzCredentials.validateCookie("session=x; second=")).doesNotThrowAnyException();
        assertThat(new QrzSettingsModels.XmlChange(QrzSettingsModels.Action.REPLACE, "AA1AA", "private-password").toString())
            .doesNotContain("private-password");
        assertThat(new QrzSettingsModels.WebUpdate(null, null, QrzSettingsModels.WebAction.COOKIE,
            null, null, "private-cookie", null).toString())
            .doesNotContain("private-cookie");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"x\r\ny", "x\u0000y", "\uD800"})
    void invalidPasswordsAreRejectedWithoutInputInError(String password) {
        assertThatThrownBy(() -> QrzCredentials.validateXml("AA1AA", password)).isInstanceOf(ResponseStatusException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"Cookie: session=x", "session=x; Secure", "session=x;", "session=x\r\nHeader: y", "会话=x", "no-equals"})
    void invalidCookiesAreRejected(String cookie) {
        assertThatThrownBy(() -> QrzCredentials.validateCookie(cookie)).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void lengthsAboveLimitsAreRejected() {
        assertThatThrownBy(() -> QrzCredentials.validateXml("A".repeat(129), "pass")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> QrzCredentials.validateXml("AA1AA", "x".repeat(1025))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> QrzCredentials.validateCookie("a=" + "x".repeat(16_383))).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void binaryHostSecretReadsUtf8AndRejectsCrossInstanceOrMalformedEncoding() {
        var client = mock(ReactiveExtensionClient.class);
        var credentials = new QrzCredentials(client);
        var secret = new Secret();
        String ref = "qsl-eqsl-qrz-test";
        secret.setMetadata(RequestIdentity.metadata(ref));
        secret.setData(Map.of("callsignId", "one".getBytes(StandardCharsets.UTF_8),
            "method", "XML".getBytes(StandardCharsets.UTF_8), "username", "AA1AA".getBytes(StandardCharsets.UTF_8),
            "value", " 密码 ".getBytes(StandardCharsets.UTF_8)));
        when(client.fetch(Secret.class, ref)).thenReturn(Mono.just(secret));
        assertThat(credentials.find("one", QrzSettingsModels.Method.XML, ref).block().value).isEqualTo(" 密码 ");
        assertThatThrownBy(() -> credentials.find("other", QrzSettingsModels.Method.XML, ref).block())
            .isInstanceOf(ResponseStatusException.class);
        secret.setData(Map.of("callsignId", new byte[] {(byte) 0xc3, 0x28}));
        assertThatThrownBy(() -> credentials.find("one", QrzSettingsModels.Method.XML, ref).block())
            .isInstanceOf(ResponseStatusException.class);
    }
}
