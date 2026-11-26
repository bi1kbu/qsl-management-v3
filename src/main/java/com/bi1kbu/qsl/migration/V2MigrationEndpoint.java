package com.bi1kbu.qsl.migration;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** The only HTTP entry to private migration records; each service action verifies superuser access. */
@Component
public class V2MigrationEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final V2MigrationService migrations;
    private final V2MigrationArchive archive;

    public V2MigrationEndpoint(AccessControl access, V2MigrationService migrations, V2MigrationArchive archive) {
        this.access = access;
        this.migrations = migrations;
        this.archive = archive;
    }

    public record ContinueInput(Long version) { }

    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/v2-migration", request -> access.currentActor().flatMap(migrations::list).flatMap(this::json))
            .POST("/v2-migration/preview", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(V2MigrationService.PreviewInput.class)
                    .switchIfEmpty(Mono.error(new ServerWebInputException("请填写迁移时区")))
                    .flatMap(input -> migrations.preview(actor, input))).flatMap(this::json))
            .GET("/v2-migration/{id}/archive", request -> access.currentActor().flatMap(actor ->
                archive.list(actor, request.pathVariable("id"), integer(request.queryParam("page").orElse("1")),
                    request.queryParam("kind").orElse(null), request.queryParam("order").orElse(null))).flatMap(this::json))
            .GET("/v2-migration/{id}/archive/{ordinal}", request -> access.currentActor().flatMap(actor ->
                archive.read(actor, request.pathVariable("id"), integer(request.pathVariable("ordinal")))).flatMap(this::json))
            .GET("/v2-migration/{id}", request -> access.currentActor().flatMap(actor ->
                migrations.detail(actor, request.pathVariable("id"))).flatMap(this::json))
            .POST("/v2-migration/{id}/draft", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(V2MigrationService.DraftInput.class)
                    .switchIfEmpty(Mono.error(new ServerWebInputException("请核对当前步骤")))
                    .flatMap(input -> migrations.saveDraft(actor, request.pathVariable("id"), input))).flatMap(this::json))
            .POST("/v2-migration/{id}/confirm", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(V2MigrationService.ConfirmInput.class)
                    .switchIfEmpty(Mono.error(new ServerWebInputException("请核对迁移内容")))
                    .flatMap(input -> migrations.confirm(actor, request.pathVariable("id"), input))).flatMap(this::json))
            .POST("/v2-migration/{id}/continue", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ContinueInput.class)
                    .switchIfEmpty(Mono.error(new ServerWebInputException("请重新读取当前任务后继续")))
                    .flatMap(input -> migrations.resume(actor, request.pathVariable("id"), input.version()))).flatMap(this::json))
            .filter((request, next) -> next.handle(request).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static int integer(String value) {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException error) { throw new ServerWebInputException("页码或资料编号无效"); }
    }

    private Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
