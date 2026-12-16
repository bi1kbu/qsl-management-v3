package com.bi1kbu.qsl.card;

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
public class PreissuedCardEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final PreissuedCardService cards;

    public PreissuedCardEndpoint(AccessControl access, PreissuedCardService cards) {
        this.access = access;
        this.cards = cards;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/preissued-cards";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> cards.list(actor, scope(request),
                number(request, "page", 1), number(request, "size", 20))).flatMap(value -> json(200, value)))
            .POST(path, request -> access.currentActor().flatMap(actor -> body(request, PreissuedCardModels.Create.class)
                .flatMap(input -> cards.create(actor, scope(request), input))).flatMap(value -> json(200, value)))
            .POST(path + "/inspect-batch", request -> access.currentActor().flatMap(actor -> body(request, PreissuedCardModels.Create.class)
                .flatMap(input -> cards.inspectBatch(actor, scope(request), input))).flatMap(value -> json(200, value)))
            .GET(path + "/activity-match", request -> access.currentActor().flatMap(actor -> cards.activityMatch(actor,
                scope(request), request.queryParam("date").orElse(null))).flatMap(value -> json(200, value)))
            .GET(path + "/{id}", request -> access.currentActor().flatMap(actor -> cards.get(actor, scope(request),
                request.pathVariable("id"))).flatMap(value -> json(200, value)))
            .POST(path + "/{id}/issue", request -> access.currentActor().flatMap(actor -> body(request, PreissuedCardModels.Issue.class)
                .flatMap(input -> cards.issue(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(value -> json(200, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(error.getStatusCode().value(),
                    new ApiModels.Error(error.getStatusCode().value(), error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }

    private static int number(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid(name + " 必须是整数"); }
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
            error -> InputText.invalid("请求内容格式无效，请核对字段类型和UTC日期时间"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(int status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
