package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationFulfilmentService;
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

/** Authenticated application card preview, confirmation/continuation, and individual item closure. */
@Component
public class ApplicationFulfilmentEndpoint implements CustomEndpoint {
    private static final String ROOT = "/instances/{callsignId}/applications/{id}";
    private final AccessControl access;
    private final ApplicationFulfilmentService fulfilment;

    public ApplicationFulfilmentEndpoint(AccessControl access, ApplicationFulfilmentService fulfilment) {
        this.access = access;
        this.fulfilment = fulfilment;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET(ROOT + "/build", request -> json(access.currentActor().flatMap(actor ->
                fulfilment.preview(actor, request.pathVariable("callsignId"), request.pathVariable("id")))))
            .POST(ROOT + "/build", request -> json(access.currentActor().flatMap(actor ->
                body(request, ApplicationFulfilmentService.Confirm.class).flatMap(input -> fulfilment.confirm(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))))
            .POST(ROOT + "/end-item", request -> json(access.currentActor().flatMap(actor ->
                body(request, ApplicationFulfilmentService.EndItem.class).flatMap(input -> fulfilment.endItem(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> error(error.getStatusCode().value(),
                    error.getReason() == null ? "请求无效" : error.getReason()))
                .onErrorResume(error -> error(HttpStatus.SERVICE_UNAVAILABLE.value(),
                    "申请建卡暂时不可用，请重新读取原申请核对办理结果")))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.switchIfEmpty(Mono.error(new IllegalStateException("Application build returned no result")))
            .flatMap(value -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").bodyValue(value));
    }

    private static Mono<ServerResponse> error(int status, String message) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(status, message));
    }
}
