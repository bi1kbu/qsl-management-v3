package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.qso.QsoService;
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
public class QslEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CallsignService callsigns;
    private final QsoService qsos;

    public QslEndpoint(AccessControl access, CallsignService callsigns, QsoService qsos) {
        this.access = access;
        this.callsigns = callsigns;
        this.qsos = qsos;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/instances", request -> access.currentActor().flatMap(callsigns::list)
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances", request -> access.currentActor().flatMap(actor ->
                body(request, ApiModels.CreateInstance.class)
                    .flatMap(input -> callsigns.create(actor, input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .GET("/instances/{callsignId}", request -> access.currentActor()
                .flatMap(actor -> callsigns.get(actor, request.pathVariable("callsignId")))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .GET("/instances/{callsignId}/qsos", request -> access.currentActor()
                .flatMap(actor -> qsos.list(actor, request.pathVariable("callsignId"),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(result -> json(HttpStatus.OK, result)))
            .POST("/instances/{callsignId}/qsos", request -> access.currentActor()
                .flatMap(actor -> body(request, ApiModels.CreateQso.class)
                    .flatMap(input -> qsos.create(actor, request.pathVariable("callsignId"), input)))
                .flatMap(result -> json(HttpStatus.CREATED, result)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error ->
                    ServerResponse.status(error.getStatusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                            error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(
            new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求内容不能为空")));
    }

    private static int number(ServerRequest request, String name, int fallback) {
        try {
            return request.queryParam(name).map(Integer::parseInt).orElse(fallback);
        } catch (NumberFormatException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " 必须是整数");
        }
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object result) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON).bodyValue(result);
    }
}
