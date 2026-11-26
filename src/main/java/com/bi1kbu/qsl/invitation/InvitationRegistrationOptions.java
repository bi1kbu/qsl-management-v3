package com.bi1kbu.qsl.invitation;

import jakarta.validation.constraints.Size;
import com.bi1kbu.qsl.api.InputText;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.content.SinglePage;
import run.halo.app.core.user.service.SignUpData;
import run.halo.app.extension.ConfigMap;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.SystemSetting;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Mirrors the supported Halo 2.27 registration configuration without redefining registration policy. */
@Component
public class InvitationRegistrationOptions {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> VALUES = new TypeReference<>() { };
    private final ReactiveExtensionClient client;
    public InvitationRegistrationOptions(ReactiveExtensionClient client) { this.client = client; }
    public Mono<Void> requireBeforeCreation(InvitationSignUpData input) {
        return get().flatMap(options -> {
            if (!options.allowRegistration()) { return Mono.error(InputText.invalid("暂不允许注册新用户")); }
            if (options.mustVerifyEmailOnRegistration() && (input.getEmail() == null || input.getEmail().isBlank()
                || input.getEmailCode() == null || input.getEmailCode().isBlank())) {
                return Mono.error(InputText.invalid("须填写注册邮箱和邮箱验证码"));
            }
            if (!options.agreements().isEmpty() && !Boolean.TRUE.equals(input.getAgreedToTerms())) {
                return Mono.error(InputText.invalid("请阅读并同意站点注册协议"));
            }
            return Mono.empty();
        });
    }
    public record Agreement(String title, String url) { }
    public record Limits(int usernameMin, int usernameMax, int passwordMin, int passwordMax) { }
    public record Options(boolean allowRegistration, boolean mustVerifyEmailOnRegistration, List<Agreement> agreements, Limits limits) { }

    public Mono<Boolean> registrationAllowed() {
        return userSettings().map(settings -> flag(settings, "allowRegistration"));
    }

    public Mono<Options> get() {
        return userSettings().flatMap(settings -> {
            boolean allow = flag(settings, "allowRegistration");
            boolean verify = flag(settings, "mustVerifyEmailOnRegistration");
            Object configuredPages = settings.get("requiredAgreementPages");
            var names = new ArrayList<String>();
            if (configuredPages != null) {
                if (!(configuredPages instanceof List<?> pages)) { throw invalidConfiguration(); }
                for (Object page : pages) {
                    if (!(page instanceof String name) || name.isBlank()) { throw invalidConfiguration(); }
                    names.add(name);
                }
            }
            return Flux.fromIterable(names).concatMap(name -> client.fetch(SinglePage.class, name)
                .switchIfEmpty(Mono.error(invalidConfiguration())).map(page -> {
                    if (page.getSpec() == null || page.getSpec().getTitle() == null) { throw invalidConfiguration(); }
                    return new Agreement(page.getSpec().getTitle(), page.getStatus() == null ? null : page.getStatus().getPermalink());
                })).collectList().map(agreements -> new Options(allow, verify, agreements, limits()));
        });
    }
    private Mono<Map<String, Object>> userSettings() {
        return Mono.zip(config(SystemSetting.SYSTEM_CONFIG_DEFAULT), config(SystemSetting.SYSTEM_CONFIG)).map(pair -> {
            Map<String, Object> settings = new LinkedHashMap<>(pair.getT1());
            settings.putAll(pair.getT2());
            return settings;
        });
    }
    private Mono<Map<String, Object>> config(String name) {
        return client.fetch(ConfigMap.class, name).map(config -> {
            String raw = config.getData() == null ? null : config.getData().get(SystemSetting.User.GROUP);
            if (raw == null || raw.isBlank()) { return Map.<String, Object>of(); }
            try { return JSON.readValue(raw, VALUES); }
            catch (RuntimeException failure) { throw invalidConfiguration(); }
        }).defaultIfEmpty(Map.of());
    }
    private static boolean flag(Map<String, Object> settings, String key) {
        Object value = settings.get(key);
        if (value == null) { return false; }
        if (value instanceof Boolean flag) { return flag; }
        throw invalidConfiguration();
    }
    private static Limits limits() {
        try {
            var username = SignUpData.class.getDeclaredField("username").getAnnotation(Size.class);
            var password = SignUpData.class.getDeclaredField("password").getAnnotation(Size.class);
            if (username == null || password == null) { throw invalidConfiguration(); }
            return new Limits(username.min(), username.max(), password.min(), password.max());
        } catch (NoSuchFieldException failure) { throw invalidConfiguration(); }
    }
    private static ResponseStatusException invalidConfiguration() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Halo 注册配置或协议页面暂不可用，请联系管理员");
    }
}
