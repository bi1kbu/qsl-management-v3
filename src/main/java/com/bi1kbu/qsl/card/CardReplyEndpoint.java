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
public class CardReplyEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CardReplyService replies;

    public CardReplyEndpoint(AccessControl access, CardReplyService replies) {
        this.access = access;
        this.replies = replies;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/received-items/{receivedId}";
        return RouterFunctions.route()
            .POST(path + "/reply-qsl", request -> access.currentActor().flatMap(actor ->
                body(request, CardReplyModels.ReplyQsl.class).flatMap(input -> replies.qsl(actor,
                    request.pathVariable("callsignId"), request.pathVariable("receivedId"), input)))
                .flatMap(value -> json(201, value)))
            .POST(path + "/reply-eyeball", request -> access.currentActor().flatMap(actor ->
                body(request, CardReplyModels.ReplyEyeball.class).flatMap(input -> replies.eyeball(actor,
                    request.pathVariable("callsignId"), request.pathVariable("receivedId"), input)))
                .flatMap(value -> json(201, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(error.getStatusCode().value(),
                    new ApiModels.Error(error.getStatusCode().value(), error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("请求格式无效，请核对字段类型与UTC日期时间"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(int status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
