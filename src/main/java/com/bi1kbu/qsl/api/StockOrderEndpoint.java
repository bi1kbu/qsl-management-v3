package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.card.CardDesignOrdering;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class StockOrderEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CardDesignOrdering ordering;

    public StockOrderEndpoint(AccessControl access, CardDesignOrdering ordering) {
        this.access = access;
        this.ordering = ordering;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/carddesign-order";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor()
                .flatMap(actor -> ordering.get(actor, request.pathVariable("callsignId"))).flatMap(this::json))
            .PUT(path, request -> access.currentActor().flatMap(actor -> request.bodyToMono(CardDesignOrdering.Input.class)
                .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")))
                .flatMap(input -> ordering.update(actor, request.pathVariable("callsignId"), input))).flatMap(this::json))
            .POST(path + "/retry-audit", request -> access.currentActor()
                .flatMap(actor -> ordering.retry(actor, request.pathVariable("callsignId"))).flatMap(this::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(value);
    }
}
