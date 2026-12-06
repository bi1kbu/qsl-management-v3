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
public class ReceivedCardEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ReceivedCardService links;
    public ReceivedCardEndpoint(AccessControl access, ReceivedCardService links) { this.access = access; this.links = links; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/received-items/{id}";
        return RouterFunctions.route()
            .GET(path + "/card-candidates", request -> access.currentActor().flatMap(actor -> links.candidates(actor,
                scope(request), request.pathVariable("id"), page(request, "page", 1), page(request, "size", 20),
                CardQuery.type(request.queryParam("type").orElse(null)), request.queryParam("call").orElse(null),
                request.queryParam("cardId").orElse(null), request.queryParam("keyword").orElse(null)))
                .flatMap(ReceivedCardEndpoint::json))
            .GET(path + "/card-links", request -> access.currentActor().flatMap(actor -> links.forReceived(actor,
                scope(request), request.pathVariable("id"))).flatMap(ReceivedCardEndpoint::json))
            .GET(path + "/matching", request -> access.currentActor().flatMap(actor -> links.matching(actor,
                scope(request), request.pathVariable("id"))).flatMap(ReceivedCardEndpoint::json))
            .POST(path + "/matching", request -> access.currentActor().flatMap(actor -> body(request, ReceivedCardModels.MatchRequest.class)
                .flatMap(input -> links.rematch(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(ReceivedCardEndpoint::json))
            .POST(path + "/card-links", request -> access.currentActor().flatMap(actor -> body(request, ReceivedCardModels.Link.class)
                .flatMap(input -> links.link(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(ReceivedCardEndpoint::json))
            .POST(path + "/card-links/{cardId}/unlink", request -> access.currentActor().flatMap(actor ->
                body(request, ReceivedCardModels.Unlink.class).flatMap(input -> links.unlink(actor, scope(request),
                    request.pathVariable("id"), request.pathVariable("cardId"), input))).flatMap(ReceivedCardEndpoint::json))
            .POST(path + "/card-links/{cardId}/move", request -> access.currentActor().flatMap(actor ->
                body(request, ReceivedCardModels.Move.class).flatMap(input -> links.move(actor, scope(request),
                    request.pathVariable("id"), request.pathVariable("cardId"), input))).flatMap(ReceivedCardEndpoint::json))
            .POST(path + "/card-links/resume-move", request -> access.currentActor().flatMap(actor ->
                body(request, ReceivedCardModels.ResumeMove.class).flatMap(input -> links.resumeMove(actor, scope(request),
                    request.pathVariable("id"), input))).flatMap(ReceivedCardEndpoint::json))
            .GET("/instances/{callsignId}/cards/{cardId}/received-links", request -> access.currentActor().flatMap(actor ->
                links.forCard(actor, scope(request), request.pathVariable("cardId"))).flatMap(ReceivedCardEndpoint::json))
            .POST("/instances/{callsignId}/cards/{cardId}/received-matching", request -> access.currentActor().flatMap(actor ->
                links.resumeCardMatching(actor, scope(request), request.pathVariable("cardId"))).then(ServerResponse.noContent().build()))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).bodyValue(
                    new ApiModels.Error(error.getStatusCode().value(), error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }
    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid(name + "必须为整数"); }
    }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
            error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
