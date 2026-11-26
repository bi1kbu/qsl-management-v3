package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.api.RequestIdentity;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.content.SinglePage;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;
import run.halo.app.infra.utils.JsonUtils;

class InvitationRegistrationOptionsTest {
    private final ReactiveExtensionClient client = mock(ReactiveExtensionClient.class);
    private final InvitationRegistrationOptions options = new InvitationRegistrationOptions(client);

    @Test
    void savedRegistrationSwitchOverridesTheDefaultWithoutReadingAgreements() {
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT))
            .thenReturn(Mono.just(config("{\"allowRegistration\":true,\"requiredAgreementPages\":[\"missing\"]}")));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG))
            .thenReturn(Mono.just(config("{\"allowRegistration\":false}")));
        assertThat(options.registrationAllowed().block()).isFalse();
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.empty());
        assertThat(options.registrationAllowed().block()).isTrue();
    }

    @Test
    void overlaysNativeSettingsAndUsesNativeAgreementPagesAndFieldLimits() {
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT)).thenReturn(Mono.just(config("{\"allowRegistration\":true,\"mustVerifyEmailOnRegistration\":false}")));
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.just(config("{\"mustVerifyEmailOnRegistration\":true,\"requiredAgreementPages\":[\"terms\"]}")));
        when(client.fetch(SinglePage.class, "terms")).thenReturn(Mono.just(JsonUtils.jsonToObject(
            "{\"apiVersion\":\"content.halo.run/v1alpha1\",\"kind\":\"SinglePage\",\"metadata\":{\"name\":\"terms\"},\"spec\":{\"title\":\"注册协议\"},\"status\":{\"permalink\":\"/terms\"}}", SinglePage.class)));
        var result = options.get().block();
        assertThat(result.allowRegistration()).isTrue(); assertThat(result.mustVerifyEmailOnRegistration()).isTrue();
        assertThat(result.agreements()).containsExactly(new InvitationRegistrationOptions.Agreement("注册协议", "/terms"));
        assertThat(result.limits()).isEqualTo(new InvitationRegistrationOptions.Limits(4, 63, 5, 257));
    }

    @Test
    void missingRequiredAgreementOrMalformedConfigurationCannotBecomeAnEmptyAgreementList() {
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG_DEFAULT)).thenReturn(Mono.empty());
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.just(config("{\"requiredAgreementPages\":[\"missing\"]}")));
        when(client.fetch(eq(SinglePage.class), anyString())).thenReturn(Mono.empty());
        assertThatThrownBy(() -> options.get().block()).isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
        when(client.fetch(ConfigMap.class, SystemSetting.SYSTEM_CONFIG)).thenReturn(Mono.just(config("{\"allowRegistration\":\"true\"}")));
        assertThatThrownBy(() -> options.get().block()).isInstanceOf(ResponseStatusException.class).hasMessageContaining("503");
    }

    private static ConfigMap config(String json) {
        var value = new ConfigMap(); value.setMetadata(RequestIdentity.metadata("settings"));
        value.setData(Map.of(SystemSetting.User.GROUP, json)); return value;
    }
}
