package com.bi1kbu.qsl.card;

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
public class CardRecordsEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CardRecordsQuery service;
    public CardRecordsEndpoint(AccessControl access, CardRecordsQuery service) { this.access = access; this.service = service; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/instances/{callsignId}/card-records", request -> access.currentActor().flatMap(actor -> list(actor, request))
                .flatMap(CardRecordsEndpoint::json))
            .GET("/instances/{callsignId}/qsos/{qsoId}/electronic-cards", request -> access.currentActor().flatMap(actor ->
                service.forQso(actor, request.pathVariable("callsignId"), request.pathVariable("qsoId"))).flatMap(CardRecordsEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
    private Mono<CardRecordsQuery.Records> list(AccessControl.Actor actor, ServerRequest request) {
        String scope = request.pathVariable("callsignId");
        var query = query(request);
        var form = form(request);
        boolean deleted = flag(request, "deleted"), pending = flag(request, "pending");
        if (flag(request, "unsentOnly")) {
            if (form != CardRecordsQuery.Form.ELECTRONIC || deleted || pending || query.delivery() != null) {
                throw InputText.invalid("仅电子卡的普通列表支持按未发卡筛选");
            }
            return service.listUnsent(actor, scope, query);
        }
        return service.list(actor, scope, query, form, deleted, pending);
    }
    private static CardQuery query(ServerRequest r) {
        return query(r, page(r, "page", 1), page(r, "size", 20));
    }
    static CardQuery exportQuery(ServerRequest r) {
        return query(r, 1, 100);
    }
    private static CardQuery query(ServerRequest r, int page, int size) {
        return CardQuery.of(r.queryParam("cardDesignId").orElse(null), r.queryParam("stage").orElse(null),
            r.queryParam("released").orElse(null), r.queryParam("delivery").orElse(null),
            page, size, r.queryParam("type").orElse(null),
            r.queryParam("exchangeId").orElse(null), r.queryParam("keyword").orElse(null))
            .orderedById(r.queryParam("idOrder").orElse(null))
            .eyeballOnly(flag(r, "eyeballOnly"));
    }
    static CardRecordsQuery.Form form(ServerRequest r) {
        String value = r.queryParam("deliveryForm").orElse(null);
        if (value == null) { return null; }
        try { return CardRecordsQuery.Form.valueOf(value); }
        catch (IllegalArgumentException bad) { throw InputText.invalid("卡片形式须为 PAPER 或 ELECTRONIC"); }
    }
    static boolean flag(ServerRequest r, String key) {
        String value = r.queryParam(key).orElse("false");
        if (!value.equals("true") && !value.equals("false")) { throw InputText.invalid(key + "须为true或false"); }
        return value.equals("true");
    }
    private static int page(ServerRequest r, String key, int fallback) {
        try { return r.queryParam(key).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException bad) { throw InputText.invalid("分页参数须为整数"); }
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
