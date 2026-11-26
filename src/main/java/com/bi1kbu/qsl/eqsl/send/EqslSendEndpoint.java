package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eqsl.card.EqslCardModels;
import com.bi1kbu.qsl.eqsl.card.EqslCardService;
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
public class EqslSendEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final EqslSendService service;
    private final EqslCardService cards;
    public EqslSendEndpoint(AccessControl access, EqslSendService service, EqslCardService cards) {
        this.access = access; this.service = service; this.cards = cards;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String tasks = "/instances/{callsignId}/eqsl-send-tasks";
        String card = "/instances/{callsignId}/eqsl-cards/{id}";
        return RouterFunctions.route()
            .GET(tasks, request -> access.currentActor().flatMap(actor -> service.list(actor, scope(request),
                page(request, "page", 1), page(request, "size", 20))).flatMap(EqslSendEndpoint::json))
            .POST(tasks, request -> access.currentActor().flatMap(actor -> body(request, EqslSendModels.Create.class)
                .flatMap(input -> service.create(actor, scope(request), input))).flatMap(EqslSendEndpoint::json))
            .GET(tasks + "/{id}", request -> access.currentActor().flatMap(actor -> service.get(actor, scope(request), id(request)))
                .flatMap(EqslSendEndpoint::json))
            .GET(tasks + "/{id}/items", request -> access.currentActor().flatMap(actor -> service.items(actor, scope(request), id(request),
                page(request, "page", 1), page(request, "size", 100))).flatMap(EqslSendEndpoint::json))
            .GET(tasks + "/{id}/items/{number}/preview", request -> access.currentActor().flatMap(actor ->
                service.preview(actor, scope(request), id(request), integer(request.pathVariable("number"))))
                .flatMap(bytes -> ServerResponse.ok().contentType(MediaType.IMAGE_PNG).header("Cache-Control", "no-store")
                    .header("X-Content-Type-Options", "nosniff").bodyValue(bytes)))
            .POST(tasks + "/{id}/confirm", request -> access.currentActor().flatMap(actor -> body(request, EqslSendModels.Version.class)
                .flatMap(input -> service.confirm(actor, scope(request), id(request), input))).flatMap(EqslSendEndpoint::json))
            .POST(tasks + "/{id}/continue", request -> access.currentActor().flatMap(actor -> body(request, EqslSendModels.Version.class)
                .flatMap(input -> service.resume(actor, scope(request), id(request), input))).flatMap(EqslSendEndpoint::json))
            .POST(tasks + "/{id}/pause", request -> access.currentActor().flatMap(actor -> body(request, EqslSendModels.Version.class)
                .flatMap(input -> service.pause(actor, scope(request), id(request), input))).flatMap(EqslSendEndpoint::json))
            .POST(tasks + "/{id}/retry-audit", request -> access.currentActor().flatMap(actor -> service.retryAudit(actor, scope(request), id(request)))
                .flatMap(EqslSendEndpoint::json))
            .GET(card, request -> access.currentActor().flatMap(actor -> cards.get(actor, scope(request), id(request))).flatMap(EqslSendEndpoint::json))
            .POST(card + "/void", request -> access.currentActor().flatMap(actor -> body(request, EqslCardModels.Void.class)
                .flatMap(input -> cards.voidCard(actor, scope(request), id(request), input))).flatMap(EqslSendEndpoint::json))
            .POST(card + "/rebuild", request -> access.currentActor().flatMap(actor -> body(request, EqslCardModels.Rebuild.class)
                .flatMap(input -> cards.rebuild(actor, scope(request), id(request), input))).flatMap(EqslSendEndpoint::json))
            .POST(card + "/send", request -> access.currentActor().flatMap(actor -> body(request, EqslSendModels.Resend.class)
                .flatMap(input -> service.resend(actor, scope(request), id(request), input))).flatMap(EqslSendEndpoint::json))
            .POST(card + "/retry-audit", request -> access.currentActor().flatMap(actor -> cards.retryAudit(actor, scope(request), id(request)))
                .flatMap(EqslSendEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static String id(ServerRequest request) { return request.pathVariable("id"); }
    private static int page(ServerRequest request, String key, int fallback) {
        return request.queryParam(key).map(EqslSendEndpoint::integer).orElse(fallback);
    }
    private static int integer(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException error) { throw InputText.invalid("分页和项目序号须为整数"); }
    }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
