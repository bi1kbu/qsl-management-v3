package com.bi1kbu.qsl.papermail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.eqsl.mail.EqslMailConfiguration;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.extension.Secret;
import tools.jackson.databind.json.JsonMapper;

class PaperMailGatewayTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final EqslSmtpSender sender = mock(EqslSmtpSender.class);
    private final PaperMailGateway gateway = new PaperMailGateway(new EqslMailConfiguration(client), sender);

    @Test void preparationReadsCurrentHaloConfigurationAndOneTextSendRunsOnBlockingWorker() {
        configured(true, "station@example.test");
        var prepared = gateway.prepare().block(Duration.ofSeconds(3));
        verifyNoInteractions(sender);
        assertThat(prepared.toString()).isEqualTo("PaperMailPrepared[redacted]");
        var accepted = new EqslSmtpSender.Result(EqslSmtpSender.Outcome.ACCEPTED,
            EqslSmtpSender.Reason.SERVER_ACCEPTED, null, Instant.now(), true);
        when(sender.sendText(any(), any())).thenAnswer(call -> {
            EqslMailConfiguration.Configuration configuration = call.getArgument(0);
            assertThat(configuration.senderAddress()).isEqualTo("station@example.test");
            assertThat(configuration.displayName()).isEqualTo("测试电台");
            assertThat(Thread.currentThread().getName()).contains("boundedElastic");
            assertThat(call.getArgument(1).toString()).doesNotContain("confirmed@example.test", "保存时正文");
            return accepted;
        });
        // Configuration is captured before STARTED; a later settings change does not alter that attempt.
        configured(false, "changed@example.test");
        assertThat(prepared.send(notice()).block(Duration.ofSeconds(3))).isSameAs(accepted);
        verify(sender, times(1)).sendText(any(), any());
        verify(sender, never()).send(any(), any());
        assertThatThrownBy(() -> gateway.prepare().block(Duration.ofSeconds(3))).isInstanceOf(ResponseStatusException.class);
        verify(client, never()).create(any()); verify(client, never()).update(any());
    }

    @Test void disabledOrMissingSmtpConfigurationCannotReachTheSenderOrExposeSecrets() {
        configured(false, "station@example.test");
        assertThatThrownBy(() -> gateway.prepare().block(Duration.ofSeconds(3)))
            .isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
                assertThat(failure.getCause()).isNull();
                assertThat(failure.toString()).doesNotContain("SYNTHETIC_SECRET", "station@example.test");
            });
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.empty());
        assertThatThrownBy(() -> gateway.prepare().block(Duration.ofSeconds(3))).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(sender);
    }

    private void configured(boolean enabled, String address) {
        var secret = new Secret();
        secret.setStringData(Map.of("default-email-notifier.json", JsonMapper.builder().build().writeValueAsString(Map.of("sender", Map.of(
            "enable", enabled, "host", "smtp.example.invalid", "port", 587, "encryption", "TLS",
            "username", "account@example.test", "password", "SYNTHETIC_SECRET", "sender", address, "displayName", "测试电台")))));
        when(client.fetch(Secret.class, "notifier-setting-secret")).thenReturn(Mono.just(secret));
    }

    private static PaperMailNotice notice() {
        var event = new PaperMailEvent("event", "scope", PaperMailEvent.Scene.PRODUCED, "card", "BI1KBU", "JA1ABC",
            List.of("card"), "confirmed@example.test", Instant.parse("2026-12-06T00:00:00Z"), null, null, null, PaperMailEvent.currentSession());
        var notice = new PaperMailNotice(); notice.setMetadata(RequestIdentity.metadata(PaperMailService.idFor(event)));
        notice.setSpec(new PaperMailNotice.Spec(event, PaperMailSettings.Policy.MANUAL, "固定标题", "保存时正文\n第二行",
            null, "operator", event.occurredAt(), false));
        return notice;
    }
}
