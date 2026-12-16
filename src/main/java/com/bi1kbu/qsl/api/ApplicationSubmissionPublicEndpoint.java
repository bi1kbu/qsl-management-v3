package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationIntakeService;
import com.bi1kbu.qsl.application.ApplicationCooldownException;
import java.time.Instant;
import com.bi1kbu.qsl.application.PublicModels;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class ApplicationSubmissionPublicEndpoint implements CustomEndpoint {
    private final ApplicationIntakeService submissions;
    public ApplicationSubmissionPublicEndpoint(ApplicationIntakeService submissions) { this.submissions = submissions; }

    public record ReviewPendingError(int status, String message, String code) { }
    public record CooldownError(int status, String message, String code, Instant retryAt, long retryAfterSeconds) { }

    public record Submit(String callsignId, PublicModels.Submission application, String verificationProof) { }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route().POST("/public-applications/submit", request -> json(request.bodyToMono(Submit.class)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("申请字段或格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供申请资料")))
            .flatMap(input -> submissions.submitPublic(input.callsignId(), input.application(), input.verificationProof())))).build();
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE)))
            .flatMap(value -> response(200).bodyValue(value)).onErrorResume(error -> {
            if (error instanceof ApplicationIntakeService.ReviewPending pending) {
                return response(503).bodyValue(new ReviewPendingError(503, pending.getReason(), "APPLICATION_REVIEW_PENDING"));
            }
            if (error instanceof ApplicationCooldownException cooldown) {
                return response(429).header("Retry-After", Long.toString(cooldown.retryAfterSeconds()))
                    .bodyValue(new CooldownError(429, cooldown.getReason(), "APPLICATION_COOLDOWN",
                        cooldown.retryAt(), cooldown.retryAfterSeconds()));
            }
            int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 503;
            String message = error instanceof ResponseStatusException e && status >= 400 && status < 500
                && e.getReason() != null ? e.getReason() : "暂时无法确认提交结果，请保留本页并核对原申请";
            return response(status).bodyValue(new ApiModels.Error(status, message));
        });
    }

    private static ServerResponse.BodyBuilder response(int status) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
    }
}
