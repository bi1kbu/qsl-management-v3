package com.bi1kbu.qsl.cardbuild;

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
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class CardBuildEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CardBuildService service;

    public CardBuildEndpoint(AccessControl access, CardBuildService service) {
        this.access = access;
        this.service = service;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/card-builds";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> service.list(actor,
                request.pathVariable("callsignId"), integer(request, "page", 1),
                integer(request, "size", 20), request.queryParam("order").orElse(null))).flatMap(CardBuildEndpoint::json))
            .POST(path, request -> access.currentActor().flatMap(actor ->
                body(request, CardBuildModels.Create.class).flatMap(input -> service.create(actor,
                    request.pathVariable("callsignId"), input))).flatMap(CardBuildEndpoint::json))
            .GET(path + "/{id}", request -> access.currentActor().flatMap(actor -> service.get(actor,
                request.pathVariable("callsignId"), request.pathVariable("id")))
                .flatMap(CardBuildEndpoint::json))
            .GET(path + "/{id}/items", request -> access.currentActor().flatMap(actor -> service.items(actor,
                request.pathVariable("callsignId"), request.pathVariable("id"),
                integer(request, "page", 1), integer(request, "size", 20)))
                .flatMap(CardBuildEndpoint::json))
            .POST(path + "/{id}/confirm", request -> access.currentActor().flatMap(actor ->
                body(request, CardBuildModels.Continue.class).flatMap(input -> service.confirm(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))
                .flatMap(CardBuildEndpoint::json))
            .POST(path + "/{id}/continue", request -> access.currentActor().flatMap(actor ->
                body(request, CardBuildModels.Continue.class).flatMap(input -> service.resume(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input)))
                .flatMap(CardBuildEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static int integer(ServerRequest request, String name, int fallback) {
        try { return Integer.parseInt(request.queryParam(name).orElse(Integer.toString(fallback))); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数无效"); }
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
