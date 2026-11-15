package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationCorrectionModels;
import com.bi1kbu.qsl.application.ApplicationCorrectionService;
import com.bi1kbu.qsl.application.PublicBureauDirectory;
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
import tools.jackson.databind.annotation.JsonDeserialize;

/** Credentials are carried in the POST body, never in URL query strings or logs. */
@Component
public class ApplicationCorrectionPublicEndpoint implements CustomEndpoint {
    private final ApplicationCorrectionService corrections;
    private final PublicBureauDirectory bureaus;

    public ApplicationCorrectionPublicEndpoint(ApplicationCorrectionService corrections, PublicBureauDirectory bureaus) {
        this.corrections = corrections;
        this.bureaus = bureaus;
    }

    public record Bureaus(ApplicationCorrectionModels.Access access, String query,
                          @JsonDeserialize(using = IntegerInput.class) Long page,
                          @JsonDeserialize(using = IntegerInput.class) Long size) { }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/application-correction/view", request -> json(body(request, ApplicationCorrectionModels.Access.class)
                .flatMap(corrections::view)))
            .POST("/application-correction/submit", request -> json(body(request, ApplicationCorrectionModels.PublicSubmit.class)
                .flatMap(corrections::submit)))
            .POST("/application-correction/bureaus", request -> json(body(request, Bureaus.class).flatMap(input -> {
                int page = number(input.page(), 1, Integer.MAX_VALUE);
                int size = number(input.size(), 20, 100);
                return corrections.view(input.access()).then(Mono.defer(() -> bureaus.query(page, size, input.query())));
            })))
            .build();
    }

    private static int number(Long value, int fallback, int limit) {
        if (value == null) { return fallback; }
        if (value < 1 || value > limit) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
        return value.intValue();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("补正字段或格式无效；通知邮箱固定，不能修改"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供完整补正资料")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.flatMap(value -> response(200).bodyValue(value)).onErrorResume(error -> {
            int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 503;
            String message = status == 404 ? "此补正入口不可用"
                : error instanceof ResponseStatusException e && (status == 400 || status == 409) && e.getReason() != null
                    ? e.getReason() : "暂时无法完成，请重新读取进度并核对结果";
            return response(status).bodyValue(new ApiModels.Error(status, message));
        });
    }

    private static ServerResponse.BodyBuilder response(int status) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
    }
}
