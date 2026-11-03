package com.bi1kbu.qsl.backup;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.core.io.FileSystemResource;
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
public class BackupEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final BackupService backups;

    public BackupEndpoint(AccessControl access, BackupService backups) {
        this.access = access;
        this.backups = backups;
    }

    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/backups", request -> access.currentActor().flatMap(backups::list).flatMap(this::json))
            .POST("/backups", request -> access.currentActor().flatMap(backups::create).flatMap(this::json))
            .POST("/backups/import", request -> access.currentActor().flatMap(actor -> backups.upload(actor,
                request.queryParam("policyName").orElse(null), request.exchange().getRequest().getBody())).flatMap(this::json))
            .GET("/backups/{id}", request -> access.currentActor().flatMap(actor ->
                backups.detail(actor, request.pathVariable("id"))).flatMap(this::json))
            .POST("/backups/{id}/restore", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(BackupService.RestoreInput.class)
                    .switchIfEmpty(Mono.error(new org.springframework.web.server.ServerWebInputException("请确认恢复预检")))
                    .flatMap(input -> backups.restore(actor, request.pathVariable("id"), input))).flatMap(this::json))
            .POST("/backups/{id}/continue", request -> access.currentActor().flatMap(actor ->
                backups.resume(actor, request.pathVariable("id"))).flatMap(this::json))
            .DELETE("/backups/{id}/files", request -> access.currentActor().flatMap(actor ->
                backups.clean(actor, request.pathVariable("id"))).flatMap(this::json))
            .GET("/backups/{id}/download", request -> access.currentActor().flatMap(actor ->
                backups.download(actor, request.pathVariable("id"))).flatMap(path -> ServerResponse.ok()
                    .contentType(MediaType.parseMediaType("application/zip"))
                    .header("Content-Disposition", "attachment; filename=\"" + request.pathVariable("id") + ".zip\"")
                    .header("Cache-Control", "no-store").bodyValue(new FileSystemResource(path))))
            .filter((request, next) -> next.handle(request).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
