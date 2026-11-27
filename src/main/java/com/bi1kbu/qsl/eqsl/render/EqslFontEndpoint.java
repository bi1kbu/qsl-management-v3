package com.bi1kbu.qsl.eqsl.render;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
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
public class EqslFontEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final EqslFonts fonts;

    public EqslFontEndpoint(AccessControl access, EqslFonts fonts) { this.access = access; this.fonts = fonts; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/eqsl-fonts";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(fonts::list).flatMap(EqslFontEndpoint::json))
            .POST(path, request -> access.currentActor().flatMap(actor -> fonts.upload(actor, upload(request)))
                .flatMap(EqslFontEndpoint::json))
            .POST(path + "/{id}/disable", request -> access.currentActor()
                .flatMap(actor -> fonts.disable(actor, request.pathVariable("id"))).flatMap(EqslFontEndpoint::json))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> fonts.retryAudit(actor, request.pathVariable("id"))).flatMap(EqslFontEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static Mono<byte[]> upload(ServerRequest request) {
        return Mono.defer(() -> {
            if (request.headers().contentLength().orElse(0) > EqslFontFiles.MAX_BYTES) { return Mono.error(tooLarge()); }
            return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), EqslFontFiles.MAX_BYTES)
                .onErrorMap(DataBufferLimitException.class, failure -> tooLarge())
                .map(buffer -> {
                    try {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        return bytes;
                    } finally { DataBufferUtils.release(buffer); }
                }).switchIfEmpty(Mono.error(InputText.invalid("请选择字体文件")));
        });
    }

    private static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "字体文件不能超过 24 MiB");
    }

    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
