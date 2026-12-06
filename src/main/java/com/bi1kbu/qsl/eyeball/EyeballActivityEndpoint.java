package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.AccessControl;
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

@Component
public class EyeballActivityEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final EyeballActivityService activities;

    public EyeballActivityEndpoint(AccessControl access, EyeballActivityService activities) {
        this.access = access;
        this.activities = activities;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/eyeball-activities";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor()
                .flatMap(actor -> activities.list(actor, request.pathVariable("callsignId")))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path, request -> access.currentActor()
                .flatMap(actor -> body(request, EyeballActivityService.Create.class)
                    .flatMap(input -> activities.create(actor, request.pathVariable("callsignId"), input)))
                .flatMap(value -> json(HttpStatus.CREATED, value)))
            .PUT(path + "/{id}", request -> access.currentActor()
                .flatMap(actor -> body(request, EyeballActivityService.Edit.class)
                    .flatMap(input -> activities.edit(actor, request.pathVariable("callsignId"),
                        request.pathVariable("id"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> activities.retryAudit(actor, request.pathVariable("callsignId"),
                    request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(
                    HttpStatus.valueOf(error.getStatusCode().value()),
                    new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("请求内容格式无效，请核对字段类型和UTC日期时间"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
