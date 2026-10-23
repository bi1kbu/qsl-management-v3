package com.bi1kbu.qsl.exportlog;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.ContentDisposition;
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
public class ExportEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ExportService service;

    public ExportEndpoint(AccessControl access, ExportService service) {
        this.access = access;
        this.service = service;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/exports";
        return RouterFunctions.route()
            .POST(path + "/preview", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ExportModels.Request.class).flatMap(input ->
                    service.preview(actor, request.pathVariable("callsignId"), input)))
                .flatMap(preview -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(preview)))
            .POST(path + "/download", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ExportModels.Request.class).flatMap(input ->
                    service.download(actor, request.pathVariable("callsignId"), input)))
                .flatMap(file -> ServerResponse.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header("Cache-Control", "no-store")
                    .header("Content-Disposition", ContentDisposition.attachment().filename(file.filename()).build().toString())
                    .bodyValue(file.bytes())))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
}
