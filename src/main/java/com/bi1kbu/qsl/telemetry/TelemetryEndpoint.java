package com.bi1kbu.qsl.telemetry;

import com.bi1kbu.qsl.api.ApiModels;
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
public class TelemetryEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final TelemetryService service;
    private final TelemetryLogService logs;
    public TelemetryEndpoint(AccessControl access, TelemetryService service, TelemetryLogService logs) {
        this.access = access; this.service = service; this.logs = logs;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/telemetry", request -> access.currentActor().flatMap(service::get).flatMap(this::json))
            .GET("/telemetry/logs", request -> access.currentActor().flatMap(actor -> logs.list(actor,
                page(request, "page", 1), page(request, "size", 20))).flatMap(this::json))
            .GET("/telemetry/logs/{id}", request -> access.currentActor().flatMap(actor ->
                logs.get(actor, request.pathVariable("id"))).flatMap(this::json))
            .POST("/telemetry/preview", request -> access.currentActor().flatMap(service::preview).flatMap(this::json))
            .POST("/telemetry/participation", request -> access.currentActor().flatMap(actor ->
                body(request, TelemetryModels.ParticipationInput.class).flatMap(input -> service.participate(actor, input))).flatMap(this::json))
            .POST("/telemetry/retry", request -> access.currentActor().flatMap(actor ->
                body(request, TelemetryModels.VersionInput.class).flatMap(input -> service.retry(actor, input))).flatMap(this::json))
            .POST("/telemetry/audit-retry", request -> access.currentActor().flatMap(actor ->
                body(request, TelemetryModels.VersionInput.class).flatMap(input -> service.retryAudit(actor, input))).flatMap(this::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(new ServerWebInputException("须提供当前设置版本及操作内容")));
    }
    private int page(ServerRequest request, String name, int defaultValue) {
        try { return Integer.parseInt(request.queryParam(name).orElse(Integer.toString(defaultValue))); }
        catch (NumberFormatException error) { throw new ServerWebInputException("页码及每页数量须为整数"); }
    }
    private Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
