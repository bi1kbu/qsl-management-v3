package com.bi1kbu.qsl.importlog;

import com.bi1kbu.qsl.adif.AdifParser;
import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.MediaType;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.http.codec.multipart.FormFieldPart;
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
public class ImportEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ImportService service;
    public ImportEndpoint(AccessControl access, ImportService service) {
        this.access = access; this.service = service;
    }
    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/imports";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> service.list(actor,
                request.pathVariable("callsignId"), integer(request, "page", 1), integer(request, "size", 20))).flatMap(ImportEndpoint::json))
            .POST(path, request -> access.currentActor().flatMap(actor -> request.multipartData().flatMap(parts -> {
                if (!(parts.getFirst("file") instanceof FilePart file)
                    || !(parts.getFirst("format") instanceof FormFieldPart format)) {
                    return Mono.error(InputText.invalid("请选择原文件和解析格式"));
                }
                return service.upload(actor, request.pathVariable("callsignId"), file, format(format.value()));
            })).flatMap(ImportEndpoint::json))
            .GET(path + "/{id}", request -> access.currentActor().flatMap(actor -> service.get(actor,
                request.pathVariable("callsignId"), request.pathVariable("id"))).flatMap(ImportEndpoint::json))
            .GET(path + "/{id}/preview", request -> access.currentActor().flatMap(actor -> service.preview(actor,
                request.pathVariable("callsignId"), request.pathVariable("id"), format(request.queryParam("format").orElse("ADI")),
                integer(request, "page", 1), integer(request, "size", 20))).flatMap(ImportEndpoint::json))
            .GET(path + "/{id}/entries", request -> access.currentActor().flatMap(actor -> service.entries(actor,
                request.pathVariable("callsignId"), request.pathVariable("id"),
                integer(request, "page", 1), integer(request, "size", 20))).flatMap(ImportEndpoint::json))
            .GET(path + "/{id}/original", request -> access.currentActor().flatMap(actor -> service.original(actor,
                request.pathVariable("callsignId"), request.pathVariable("id"))).flatMap(ImportEndpoint::json))
            .POST(path + "/{id}/confirm", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ImportModels.Confirm.class).flatMap(input -> service.confirm(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input))).flatMap(ImportEndpoint::json))
            .POST(path + "/{id}/continue", request -> access.currentActor().flatMap(actor ->
                request.bodyToMono(ImportModels.Continue.class).flatMap(input -> service.resume(actor,
                    request.pathVariable("callsignId"), request.pathVariable("id"), input.version()))).flatMap(ImportEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
    private static AdifParser.Format format(String value) {
        try { return AdifParser.Format.valueOf(value); }
        catch (IllegalArgumentException error) { throw InputText.invalid("文件格式须为 ADI、ADI_UTF8 或 ADX"); }
    }
    private static int integer(ServerRequest request, String name, int fallback) {
        try { return Integer.parseInt(request.queryParam(name).orElse(Integer.toString(fallback))); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数无效"); }
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
