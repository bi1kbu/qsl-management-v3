package com.bi1kbu.qsl.importlog;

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
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class ImportReviewEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ImportReviewService service;
    public ImportReviewEndpoint(AccessControl access, ImportReviewService service) { this.access = access; this.service = service; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/imports/{id}/entries/{number}";
        return RouterFunctions.route()
            .GET(path + "/review", request -> access.currentActor().flatMap(actor -> service.review(actor,
                request.pathVariable("callsignId"), request.pathVariable("id"), number(request),
                request.queryParam("targetId").orElse(null), integer(request, "page", 1), integer(request, "size", 20)))
                .flatMap(ImportReviewEndpoint::json))
            .POST(path + "/resolve", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ImportReviewModels.Resolve.class).flatMap(input -> service.resolve(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), number(request), input)))
                .flatMap(ImportReviewEndpoint::json))
            .POST(path + "/continue", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ImportModels.Continue.class).flatMap(input -> service.resume(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), number(request), input.version())))
                .flatMap(ImportReviewEndpoint::json))
            .GET("/instances/{callsignId}/qsos/{qsoId}/sources", request -> access.currentActor().flatMap(actor ->
                service.sources(actor, request.pathVariable("callsignId"), request.pathVariable("qsoId")))
                .flatMap(ImportReviewEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
    private static int number(ServerRequest request) {
        try { return Integer.parseInt(request.pathVariable("number")); }
        catch (NumberFormatException error) { throw InputText.invalid("导入行号无效"); }
    }
    private static int integer(ServerRequest request, String name, int fallback) {
        try { return Integer.parseInt(request.queryParam(name).orElse(Integer.toString(fallback))); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数无效"); }
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
