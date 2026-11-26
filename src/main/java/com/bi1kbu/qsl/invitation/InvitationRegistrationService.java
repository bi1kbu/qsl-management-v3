package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.reference.ReferenceOperations;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.User;
import run.halo.app.core.user.service.UserService;
import run.halo.app.core.user.service.UserPreCreatingHandler;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.extensionpoint.ExtensionGetter;

/** One native invocation per durable command. A status check can never invoke signUp. */
@Component
public class InvitationRegistrationService {
    private static final Set<String> PRE_CREATION_REJECTIONS = Set.of(
        "run.halo.app.infra.exception.UnsatisfiedAttributeValueException",
        "run.halo.app.infra.exception.RestrictedNameException",
        "run.halo.app.infra.exception.AgreementNotAcceptedException",
        "run.halo.app.infra.exception.EmailVerificationFailed",
        "run.halo.app.infra.exception.EmailAlreadyTakenException",
        "run.halo.app.infra.exception.DuplicateNameException");
    private final ReactiveExtensionClient client;
    private final ReferenceOperations operations;
    private final InvitationService invitations;
    private final InvitationRegistrationValidation validation;
    private final UserService users;
    private final ExtensionGetter extensions;
    private final InvitationRegistrationOptions options;

    public InvitationRegistrationService(ReactiveExtensionClient client, ReferenceOperations operations,
                                         InvitationService invitations, InvitationRegistrationValidation validation,
                                         UserService users, ExtensionGetter extensions, InvitationRegistrationOptions options) {
        this.client = client; this.operations = operations; this.invitations = invitations;
        this.validation = validation; this.users = users; this.extensions = extensions; this.options = options;
    }

    /** Halo owns registration availability, required agreements, email verification, and the default role. */
    public Mono<InvitationModels.Result> register(InvitationModels.Register input) {
        return operations.run(() -> Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供邀请注册请求"); }
            validation.validate(input.registration());
            return invitations.requireToken(input.token()).flatMap(invitation -> {
                String id = commandId(invitation, input.requestId());
                String digest = digest(input.registration());
                return client.fetch(InvitationRegistration.class, id).flatMap(existing -> {
                    if (!digest.equals(existing.getSpec().inputDigest())) {
                        throw InvitationService.conflict("此请求编号已用于其他注册资料，请核对原请求");
                    }
                    return checkWithinGate(invitation, existing);
                }).switchIfEmpty(Mono.defer(() -> invitations.available(invitation).then(options.requireBeforeCreation(input.registration()))
                    .then(requireHandler()).then(Mono.defer(() -> {
                    var command = new InvitationRegistration();
                    command.setMetadata(RequestIdentity.metadata(id));
                    command.setSpec(new InvitationRegistration.Spec(invitation.getMetadata().getName(), input.requestId(),
                        input.registration().getUsername(), digest, Instant.now()));
                    command.setState(InvitationRegistration.State.STARTED);
                    return operations.write(client.create(command))
                        .flatMap(saved -> invitations.reserve(invitation, id).flatMap(reserved -> invokeNative(reserved, saved, input.registration())))
                        .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                            "注册请求结果待核对，请保留原请求编号并查询结果，不要重新注册", error));
                }))));
            });
        }));
    }

    public Mono<InvitationModels.Result> check(InvitationModels.Check input) {
        return operations.run(() -> Mono.defer(() -> {
            if (input == null) { throw InputText.invalid("须提供原注册请求编号"); }
            return invitations.requireToken(input.token()).flatMap(invitation -> client.fetch(InvitationRegistration.class,
                    commandId(invitation, input.requestId()))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "尚未查到此注册命令，请勿据此认定账号未创建；保留原请求并联系管理员核对")))
                .flatMap(command -> checkWithinGate(invitation, command)));
        }));
    }

    private Mono<InvitationModels.Result> invokeNative(RegistrationInvitation invitation, InvitationRegistration command,
                                                      InvitationSignUpData input) {
        var marker = new InvitationUserCreatingHandler.Marker(command.getMetadata().getName(),
            invitation.getMetadata().getName(), command.getSpec().username());
        // Catch only the native call. Failures while recording its result must never be reclassified as native validation failures.
        return Mono.defer(() -> users.signUp(input))
            .contextWrite(context -> InvitationUserCreatingHandler.context(context, marker))
            .map(user -> new NativeResult(user, null))
            .switchIfEmpty(Mono.just(new NativeResult(null, new IllegalStateException("Native registration returned no user"))))
            .onErrorResume(error -> Mono.just(new NativeResult(null, error)))
            .flatMap(result -> {
                if (result.error() != null) {
                    boolean rejected = !marker.entered().get()
                        && PRE_CREATION_REJECTIONS.contains(result.error().getClass().getName());
                    command.setState(rejected ? InvitationRegistration.State.FAILED : InvitationRegistration.State.UNKNOWN);
                    command.setReason(rejected ? rejectionReason(result.error())
                        : "注册结果待核对；不会再次创建账号，请保留原请求并核对结果");
                    command.setCompletedAt(rejected ? Instant.now() : null);
                    return operations.write(client.update(command)).flatMap(saved -> invitations.conclude(invitation, saved)
                        .then(result(saved)));
                }
                if (!InvitationUserCreatingHandler.matches(result.user(), command)) {
                    command.setState(InvitationRegistration.State.UNKNOWN);
                    command.setReason("原生注册已返回，但缺少本次创建证明；请联系管理员核对，不要再次注册");
                    return operations.write(client.update(command)).flatMap(InvitationRegistrationService::result);
                }
                command.setState(InvitationRegistration.State.COMPLETED);
                command.setUserCreatedAt(result.user().getMetadata().getCreationTimestamp());
                command.setCompletedAt(Instant.now());
                command.setReason(null);
                return operations.write(client.update(command)).flatMap(saved -> invitations.conclude(invitation, saved)
                    .then(result(saved, true)));
            });
    }

    private Mono<InvitationModels.Result> checkWithinGate(RegistrationInvitation invitation, InvitationRegistration command) {
        if (!Objects.equals(command.getSpec().invitationId(), invitation.getMetadata().getName())) {
            return Mono.error(InvitationService.conflict("注册命令与邀请码不符"));
        }
        if (command.getState() == InvitationRegistration.State.FAILED
            || command.getState() == InvitationRegistration.State.COMPLETED) {
            return invitations.conclude(invitation, command).then(client.fetch(User.class, command.getSpec().username())
                .map(user -> InvitationUserCreatingHandler.matches(user, command)).defaultIfEmpty(false))
                .flatMap(matches -> result(command, matches));
        }
        return client.fetch(User.class, command.getSpec().username()).map(user -> {
            boolean matches = InvitationUserCreatingHandler.matches(user, command);
            if (matches) { command.setUserCreatedAt(user.getMetadata().getCreationTimestamp()); }
            command.setReason(matches
                ? "已找到本次创建的账号，但角色分配或后续处理未确认完成；请联系管理员核对，不要再次注册"
                : "尚未确认本次注册完成；同名账号不构成成功证明，请联系管理员核对，不要再次注册");
            return matches;
        }).defaultIfEmpty(false).flatMap(matches -> {
            command.setState(InvitationRegistration.State.UNKNOWN);
            if (!matches) {
                command.setReason("尚未确认本次注册完成；同名账号不构成成功证明，请联系管理员核对，不要再次注册");
            }
            return operations.write(client.update(command)).flatMap(saved -> result(saved, matches));
        });
    }

    private Mono<Void> requireHandler() {
        return extensions.getExtensions(UserPreCreatingHandler.class).any(handler -> handler instanceof InvitationUserCreatingHandler)
            .flatMap(found -> found ? Mono.empty() : Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "邀请注册创建证明处理器尚未就绪，请联系管理员")));
    }
    private static Mono<InvitationModels.Result> result(InvitationRegistration command) {
        return result(command, false);
    }
    private static Mono<InvitationModels.Result> result(InvitationRegistration command, boolean currentAccountMatches) {
        return Mono.just(new InvitationModels.Result(command.getSpec().requestId(), command.getState(),
            command.getSpec().username(), command.getUserCreatedAt() != null, currentAccountMatches, command.getReason()));
    }
    private static String commandId(RegistrationInvitation invitation, String requestId) {
        return RequestIdentity.name("invitation-registration", invitation.getMetadata().getName(), requestId);
    }
    private static String digest(InvitationSignUpData input) {
        // Password and verification code are deliberately excluded; persisted commands are never reinvoked.
        return RequestIdentity.digest(input.getUsername(), input.getDisplayName(), input.getEmail(),
            Objects.toString(input.getAgreedToTerms(), null));
    }
    private static String rejectionReason(Throwable error) {
        return switch (error.getClass().getSimpleName()) {
            case "EmailVerificationFailed" -> "邮箱验证码无效或缺失，请重新填写后发起新的注册请求";
            case "EmailAlreadyTakenException" -> "此邮箱已被验证使用，请核对注册邮箱";
            case "DuplicateNameException" -> "用户名已存在，请登录原账号或选择其他用户名";
            case "AgreementNotAcceptedException" -> "请阅读并同意站点注册协议";
            case "RestrictedNameException" -> "用户名或显示名称受站点限制，请更正后再提交";
            default -> "站点当前不允许注册或未正确配置默认角色，请联系管理员";
        };
    }
    private record NativeResult(User user, Throwable error) { }
}
