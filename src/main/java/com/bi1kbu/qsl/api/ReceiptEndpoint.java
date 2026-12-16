package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.parcel.ParcelModels;
import com.bi1kbu.qsl.parcel.ParcelService;
import com.bi1kbu.qsl.parcel.ReceiptEntryService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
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
public class ReceiptEndpoint implements CustomEndpoint {
    private final ParcelService parcels;
    private final ReceiptEntryService entries;
    private final String page;

    public ReceiptEndpoint(ParcelService parcels, ReceiptEntryService entries) throws IOException {
        this.parcels = parcels;
        this.entries = entries;
        this.page = new ClassPathResource("receipt.html", ReceiptEndpoint.class.getClassLoader())
            .getContentAsString(StandardCharsets.UTF_8);
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/receipt", request -> response(MediaType.TEXT_HTML,
                request.queryParam("embed").filter("1"::equals).isPresent()).bodyValue(page))
            .POST("/receipt/view", request -> publicResponse(body(request).flatMap(parcels::publicView)))
            .POST("/receipt/confirm", request -> publicResponse(body(request).flatMap(parcels::confirm)))
            .POST("/receipt/entry", request -> publicResponse(body(request, ParcelModels.ReceiptEntryInput.class)
                .flatMap(input -> entries.entry(input.callsignId()))))
            .POST("/receipt/lookup", request -> publicResponse(body(request, ParcelModels.PublicNumberAccess.class)
                .flatMap(parcels::lookup)))
            .POST("/receipt/confirm-by-number", request -> publicResponse(body(request, ParcelModels.PublicNumberAccess.class)
                .flatMap(parcels::confirmByNumber)))
            .build();
    }

    private static <T> Mono<ServerResponse> publicResponse(Mono<T> result) {
        return result.flatMap(value -> response(MediaType.APPLICATION_JSON, false).bodyValue(value))
            .onErrorResume(error -> {
                int status = error instanceof ResponseStatusException exception
                    ? exception.getStatusCode().value() : 503;
                if (status < 400 || status > 599) {
                    status = 503;
                }
                String message = status == 404 ? "此确认入口不可用"
                    : status == 400 ? "请求内容无效，请核对后重试"
                    : "暂时无法完成，请重新读取后核对结果";
                return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
                    .bodyValue(new PublicFailure(status, message));
            });
    }

    private record PublicFailure(int status, String message) { }

    private static Mono<ParcelModels.PublicAccess> body(ServerRequest request) {
        return body(request, ParcelModels.PublicAccess.class);
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static ServerResponse.BodyBuilder response(MediaType type, boolean embedded) {
        return ServerResponse.ok().contentType(type).header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff")
            .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; "
                + "style-src 'self'; connect-src 'self'; frame-ancestors "
                + (embedded ? "'self'" : "'none'") + "; base-uri 'none'; form-action 'none'");
    }
}
