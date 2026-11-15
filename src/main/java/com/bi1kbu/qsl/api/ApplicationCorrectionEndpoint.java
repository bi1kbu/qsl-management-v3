package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationCorrectionModels;
import com.bi1kbu.qsl.application.ApplicationCorrectionService;
import com.bi1kbu.qsl.security.AccessControl;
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

@Component
public class ApplicationCorrectionEndpoint implements CustomEndpoint {
    private static final String ROOT = "/instances/{callsignId}/applications/{id}";
    private final AccessControl access;
    private final ApplicationCorrectionService corrections;

    public ApplicationCorrectionEndpoint(AccessControl access, ApplicationCorrectionService corrections) {
        this.access = access;
        this.corrections = corrections;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST(ROOT + "/request-correction", request -> json(access.currentActor().flatMap(actor ->
                body(request, ApplicationCorrectionModels.Request.class).flatMap(input -> corrections.request(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))))
            .GET(ROOT + "/correction-link", request -> json(access.currentActor().flatMap(actor -> corrections.link(actor,
                request.pathVariable("callsignId"), request.pathVariable("id")))))
            .POST(ROOT + "/submit-correction", request -> json(access.currentActor().flatMap(actor ->
                body(request, ApplicationCorrectionModels.StaffSubmit.class).flatMap(input -> corrections.submit(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))))
            .POST(ROOT + "/reject", request -> json(access.currentActor().flatMap(actor ->
                body(request, ApplicationCorrectionModels.Reject.class).flatMap(input -> corrections.reject(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求字段或格式无效；补正不能包含固定通知邮箱"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.flatMap(value -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value));
    }
}
