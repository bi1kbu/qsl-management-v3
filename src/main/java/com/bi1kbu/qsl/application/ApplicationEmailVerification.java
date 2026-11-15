package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.ReferenceText;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Verification state is process-local. Only an already saved application survives loss of its proof. */
@Component
public class ApplicationEmailVerification {
    private static final Duration VALIDITY = Duration.ofMinutes(10);
    private final ApplicationOperations operations;
    private final ApplicationSettingsService settings;
    private final ApplicationEmailConfiguration configuration;
    private final ApplicationVerificationMailGateway mail;
    private final ApplicationNotificationAuthor authors;
    private final ApplicationPublicRateLimits limits;
    private final Clock clock;
    private final SecureRandom random;
    private final int capacity;
    private final Map<Identity, Challenge> challenges = new HashMap<>();

    @Autowired
    public ApplicationEmailVerification(ApplicationOperations operations, ApplicationSettingsService settings,
        ApplicationEmailConfiguration configuration, ApplicationVerificationMailGateway mail,
        ApplicationPublicRateLimits limits, ApplicationNotificationAuthor authors) {
        this(operations, settings, configuration, mail, limits, authors, Clock.systemUTC(), new SecureRandom(), 10_000);
    }

    ApplicationEmailVerification(ApplicationOperations operations, ApplicationSettingsService settings,
        ApplicationEmailConfiguration configuration, ApplicationVerificationMailGateway mail,
        ApplicationPublicRateLimits limits, ApplicationNotificationAuthor authors, Clock clock, SecureRandom random, int capacity) {
        this.operations = operations;
        this.settings = settings;
        this.configuration = configuration;
        this.mail = mail;
        this.authors = authors;
        this.limits = limits;
        this.clock = clock;
        this.random = random;
        this.capacity = capacity;
    }

    public record ChallengeReceipt(Instant expiresAt) { }
    public record VerifiedReceipt(String proof, Instant expiresAt) { }

    public Mono<ChallengeReceipt> send(String scope, CardApplication.Kind kind, String requestId,
        String email, String progressToken, String sourceIp) {
        return Mono.defer(() -> {
            Identity identity = identity(scope, requestId, email, progressToken);
            return operations.run(() -> requireEnabled(identity.scope(), kind).flatMap(open ->
                configuration.requireReady().then(Mono.defer(() -> {
                    limits.requireCodeSend(sourceIp, identity.email());
                    Challenge challenge = issue(identity);
                    return mail.submit(identity.scope(), open.instance().getSpec().callsign(), identity.email(),
                            challenge.code, challenge.expiresAt)
                        .thenReturn(new ChallengeReceipt(challenge.expiresAt))
                        // A failed acknowledgement may still have emitted the message. Never re-emit it here.
                        .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "验证码通知提交失败或结果未知，请稍后重新获取验证码"));
                }))));
        });
    }

    public Mono<VerifiedReceipt> verify(String scope, CardApplication.Kind kind, String requestId,
        String email, String progressToken, String code) {
        return Mono.defer(() -> {
            Identity identity = identity(scope, requestId, email, progressToken);
            return operations.run(() -> requireEnabled(identity.scope(), kind)
                .flatMap(open -> authors.resolve(identity.scope()))
                .then(Mono.fromSupplier(() -> verifyCode(identity, code))));
        });
    }

    /** Caller holds ApplicationOperations, has checked the current setting, and has replayed saved requests first. */
    public Mono<Void> assertVerifiedWithinOperation(String scope, String requestId, String email,
        String progressToken, String proof) {
        return Mono.defer(() -> {
            Identity identity = identity(scope, requestId, email, progressToken);
            return authors.resolve(identity.scope()).then(Mono.fromRunnable(() -> assertProof(identity, proof)));
        });
    }

    private synchronized void assertProof(Identity identity, String proof) {
        Challenge challenge = current(identity);
        if (challenge.proof == null || !same(challenge.proof, proof)) { throw invalid(); }
    }

    public synchronized void close() { challenges.clear(); }

    private Mono<ApplicationSettingsService.OpenInstance> requireEnabled(String scope, CardApplication.Kind kind) {
        if (kind == null) { return Mono.error(InputText.invalid("须明确申请类型")); }
        return settings.openWithinOperation(scope, kind == CardApplication.Kind.QSL
                ? ApplicationSettingsService.Kind.QSL : ApplicationSettingsService.Kind.EYEBALL)
            .filter(ApplicationSettingsService.OpenInstance::verifyEmailEnabled)
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "此申请入口未启用邮箱验证")));
    }

    private synchronized Challenge issue(Identity identity) {
        Instant now = clock.instant();
        challenges.values().removeIf(value -> !now.isBefore(value.expiresAt));
        if (!challenges.containsKey(identity) && challenges.size() >= capacity) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "邮箱验证请求繁忙，请稍后再试");
        }
        var challenge = new Challenge(String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000)), now.plus(VALIDITY));
        challenges.put(identity, challenge);
        return challenge;
    }

    private synchronized VerifiedReceipt verifyCode(Identity identity, String code) {
        Challenge challenge = current(identity);
        if (challenge.attempts >= 5) { throw invalid(); }
        if (!same(challenge.code, code)) {
            challenge.attempts++;
            throw invalid();
        }
        if (challenge.proof == null) {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            challenge.proof = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        return new VerifiedReceipt(challenge.proof, challenge.expiresAt);
    }

    private Challenge current(Identity identity) {
        Challenge value = challenges.get(identity);
        if (value == null || !clock.instant().isBefore(value.expiresAt)) {
            challenges.remove(identity);
            throw invalid();
        }
        return value;
    }

    private static Identity identity(String scope, String requestId, String email, String progressToken) {
        String normalizedEmail = ReferenceText.email(email);
        if (normalizedEmail == null) { throw InputText.invalid("通知邮箱不能为空"); }
        if (progressToken == null || !progressToken.matches("[A-Za-z0-9_-]{43}")
            || !Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(progressToken))
                .equals(progressToken)) { throw InputText.invalid("申请查询凭据无效，请重新打开申请表单"); }
        String normalizedScope = InputText.required(scope, "呼号实例编号", 128);
        String normalizedRequest = InputText.required(requestId, "请求编号", 36);
        RequestIdentity.name("application", normalizedScope, normalizedRequest);
        return new Identity(normalizedScope, normalizedRequest, normalizedEmail, RequestIdentity.digest(progressToken));
    }

    private static boolean same(String expected, String actual) {
        return actual != null && actual.length() == expected.length()
            && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
            actual.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseStatusException invalid() {
        return InputText.invalid("邮箱验证码或验证凭据无效、已过期或错误次数已达上限，请重新获取验证码");
    }

    private record Identity(String scope, String requestId, String email, String tokenDigest) { }

    private static final class Challenge {
        private final String code;
        private final Instant expiresAt;
        private int attempts;
        private String proof;
        private Challenge(String code, Instant expiresAt) { this.code = code; this.expiresAt = expiresAt; }
    }
}
