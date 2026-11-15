package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationProgressService;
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

/** A read-only progress boundary; access credentials are read exclusively from the POST body. */
@Component
public class ApplicationProgressPublicEndpoint implements CustomEndpoint {
    private final ApplicationProgressService progress;

    public ApplicationProgressPublicEndpoint(ApplicationProgressService progress) { this.progress = progress; }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/application-progress/view", request -> json(body(request).flatMap(progress::get)))
            .build();
    }

    private static Mono<ApplicationProgressService.Access> body(ServerRequest request) {
        return request.bodyToMono(ApplicationProgressService.Access.class)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("申请进度凭据或格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供申请进度凭据")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.flatMap(value -> response(200).bodyValue(value)).onErrorResume(error -> {
            int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 503;
            String message = status == 404 ? "此申请进度链接不可用"
                : status == 400 ? "申请进度凭据或格式无效" : "暂时无法读取申请进度，请稍后重试";
            return response(status).bodyValue(new ApiModels.Error(status, message));
        });
    }

    private static ServerResponse.BodyBuilder response(int status) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
    }
}
