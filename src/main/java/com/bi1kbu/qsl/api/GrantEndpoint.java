package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.callsign.GrantModels;
import com.bi1kbu.qsl.callsign.GrantService;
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
public class GrantEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final GrantService grants;

    public GrantEndpoint(AccessControl access, GrantService grants) {
        this.access = access;
        this.grants = grants;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/instances/{callsignId}/grants", request -> access.currentActor()
                .flatMap(actor -> grants.list(actor, scope(request), number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/instances/{callsignId}/grant-target", request -> access.currentActor()
                .flatMap(actor -> body(request, GrantModels.TargetRequest.class)
                    .flatMap(input -> grants.target(actor, scope(request), input.username())))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/instances/{callsignId}/grants", request -> access.currentActor()
                .flatMap(actor -> body(request, GrantModels.Create.class)
                    .flatMap(input -> grants.create(actor, scope(request), input)))
                .flatMap(value -> json(HttpStatus.CREATED, value)))
            .PUT("/instances/{callsignId}/grants/{grantId}", request -> access.currentActor()
                .flatMap(actor -> body(request, GrantModels.Edit.class)
                    .flatMap(input -> grants.edit(actor, scope(request), id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/instances/{callsignId}/grants/{grantId}/revoke", request -> access.currentActor()
                .flatMap(actor -> body(request, GrantModels.Revoke.class)
                    .flatMap(input -> grants.revoke(actor, scope(request), id(request), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST("/instances/{callsignId}/grants/{grantId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> grants.retryAudit(actor, scope(request), id(request)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static String id(ServerRequest request) { return request.pathVariable("grantId"); }
    private static int number(ServerRequest request, String name, int fallback) {
        try { return Integer.parseInt(request.queryParam(name).orElse(Integer.toString(fallback))); }
        catch (NumberFormatException error) { throw InputText.invalid(name + "须为整数"); }
    }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
