package com.bi1kbu.qsl.exportcsv;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.qso.QsoQuery;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedQuery;
import com.bi1kbu.qsl.security.AccessControl;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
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
public class RecordCsvEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final RecordCsvService service;

    public RecordCsvEndpoint(AccessControl access, RecordCsvService service) {
        this.access = access;
        this.service = service;
    }

    @Override public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/record-exports";
        return RouterFunctions.route()
            .GET(path + "/qsos", request -> access.currentActor().flatMap(actor -> service.qsos(actor, scope(request),
                QsoQuery.of(param(request, "from"), param(request, "to"), param(request, "activityId"),
                    param(request, "band"), param(request, "mode"), param(request, "call"), param(request, "keyword"), 1, 100)
                    .withTag(param(request, "tag")).ordered(param(request, "sortBy"), param(request, "order")), deleted(request)))
                .flatMap(RecordCsvEndpoint::file))
            .GET(path + "/received-items", request -> access.currentActor().flatMap(actor -> service.receivedItems(actor, scope(request),
                ReceivedQuery.of(receivedKind(request), param(request, "number"), param(request, "call"),
                    param(request, "from"), param(request, "to"), param(request, "keyword"), 1, 100),
                deleted(request), param(request, "sortBy"), param(request, "order")))
                .flatMap(RecordCsvEndpoint::file))
            .GET(path + "/eyeball-exchanges", request -> access.currentActor().flatMap(actor ->
                service.eyeballExchanges(actor, scope(request), eyeballKind(request), param(request, "idOrder")))
                .flatMap(RecordCsvEndpoint::file))
            .filter((request, next) -> {
                request.exchange().getResponse().getHeaders().setCacheControl("no-store");
                return Mono.defer(() -> {
                    requireNoPage(request);
                    return next.handle(request);
                })
                    .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                        .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                        .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason())));
            })
            .build();
    }

    private static Mono<ServerResponse> file(CsvExports.File value) {
        return ServerResponse.ok().contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
            .header("Cache-Control", "no-store")
            .header("Content-Disposition", ContentDisposition.attachment().filename(value.filename()).build().toString())
            .bodyValue(value.bytes());
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static String param(ServerRequest request, String key) { return request.queryParam(key).orElse(null); }
    private static void requireNoPage(ServerRequest request) {
        if (request.queryParams().containsKey("page") || request.queryParams().containsKey("size")) {
            throw InputText.invalid("CSV导出使用当前筛选的跨页全部记录，不接受page或size");
        }
    }
    private static boolean deleted(ServerRequest request) {
        return switch (request.queryParam("deleted").orElse("false")) {
            case "false" -> false;
            case "true" -> true;
            default -> throw InputText.invalid("deleted须为true或false");
        };
    }
    private static ReceivedItem.Kind receivedKind(ServerRequest request) {
        String raw = param(request, "kind");
        if (raw == null) { return null; }
        try { return ReceivedItem.Kind.valueOf(raw); }
        catch (IllegalArgumentException error) { throw InputText.invalid("kind须为QSL、EYEBALL或OTHER"); }
    }
    private static EyeballExchange.Kind eyeballKind(ServerRequest request) {
        String raw = param(request, "kind");
        if (raw == null) { return null; }
        try { return EyeballExchange.Kind.valueOf(raw); }
        catch (IllegalArgumentException error) { throw InputText.invalid("kind须为ONLINE或OFFLINE"); }
    }
}
