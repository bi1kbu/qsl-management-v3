package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationEmailVerification;
import com.bi1kbu.qsl.application.CardApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** Verification belongs to one application request; neither codes nor proofs enter URLs. */
@Component
public class ApplicationEmailVerificationEndpoint implements CustomEndpoint {
    private final ApplicationEmailVerification verification;
    public ApplicationEmailVerificationEndpoint(ApplicationEmailVerification verification) { this.verification = verification; }

    public record Send(String callsignId, CardApplication.Kind kind, String requestId, String email, String progressToken) { }
    public record Verify(String callsignId, CardApplication.Kind kind, String requestId, String email, String progressToken, String code) { }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/public-applications/email/send", request -> json(body(request, Send.class).flatMap(input ->
                verification.send(input.callsignId(), input.kind(), input.requestId(), input.email(), input.progressToken(),
                    PublicRequestSource.of(request)))))
            .POST("/public-applications/email/verify", request -> json(body(request, Verify.class).flatMap(input ->
                verification.verify(input.callsignId(), input.kind(), input.requestId(), input.email(), input.progressToken(), input.code()))))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("邮箱验证请求格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供邮箱验证资料")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)))
            .flatMap(value -> response(200).bodyValue(value)).onErrorResume(error -> {
            int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 503;
            String message = error instanceof ResponseStatusException e && status >= 400 && status < 500
                && e.getReason() != null ? e.getReason() : "暂时无法完成邮箱验证，请稍后重试";
            return response(status).bodyValue(new ApiModels.Error(status, message));
        });
    }

    private static ServerResponse.BodyBuilder response(int status) {
        var result = ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
        if (status == 429) { result.header("Retry-After", "60"); }
        return result;
    }
}
