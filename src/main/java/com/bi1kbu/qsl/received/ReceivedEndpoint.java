package com.bi1kbu.qsl.received;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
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
public class ReceivedEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ReceivedService items;

    public ReceivedEndpoint(AccessControl access, ReceivedService items) {
        this.access = access;
        this.items = items;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/received-items";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> items.list(actor,
                    scope(request), page(request, "page", 1), page(request, "size", 20),
                    deleted(request), kind(request), request.queryParam("number").orElse(null),
                    request.queryParam("call").orElse(null), request.queryParam("from").orElse(null),
                    request.queryParam("to").orElse(null), request.queryParam("keyword").orElse(null),
                    request.queryParam("sortBy").orElse(null), request.queryParam("order").orElse(null)))
                .flatMap(value -> json(200, value)))
            .POST(path, request -> access.currentActor().flatMap(actor -> body(request, ReceivedModels.Create.class)
                    .flatMap(input -> items.create(actor, scope(request), input)))
                .flatMap(value -> json(201, value)))
            .GET(path + "/{id}", request -> access.currentActor()
                .flatMap(actor -> items.get(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(200, value)))
            .GET(path + "/{id}/status", request -> access.currentActor()
                .flatMap(actor -> items.status(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(200, value)))
            .PUT(path + "/{id}", request -> access.currentActor().flatMap(actor -> body(request, ReceivedModels.Edit.class)
                    .flatMap(input -> items.edit(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(value -> json(200, value)))
            .POST(path + "/{id}/received-date", request -> access.currentActor()
                .flatMap(actor -> body(request, ReceivedModels.ChangeDate.class)
                    .flatMap(input -> items.changeDate(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(value -> json(200, value)))
            .POST(path + "/{id}/soft-delete", request -> access.currentActor()
                .flatMap(actor -> body(request, ReceivedModels.Delete.class)
                    .flatMap(input -> items.softDelete(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(value -> json(200, value)))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> items.retryAudit(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(200, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(error.getStatusCode().value(),
                    new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }

    private static ReceivedItem.Kind kind(ServerRequest request) {
        String raw = request.queryParam("kind").orElse(null);
        if (raw == null) { return null; }
        try { return ReceivedItem.Kind.valueOf(raw); }
        catch (IllegalArgumentException error) { throw InputText.invalid("kind须为QSL、EYEBALL或OTHER"); }
    }

    private static boolean deleted(ServerRequest request) {
        return switch (request.queryParam("deleted").orElse("false")) {
            case "false" -> false;
            case "true" -> true;
            default -> throw InputText.invalid("deleted须为true或false");
        };
    }

    private static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid(name + " 必须是整数"); }
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("请求内容格式无效，请核对字段类型和UTC日期"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(int status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
