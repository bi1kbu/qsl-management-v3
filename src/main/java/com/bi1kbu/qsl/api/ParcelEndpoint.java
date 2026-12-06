package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.parcel.ParcelModels;
import com.bi1kbu.qsl.parcel.ParcelService;
import com.bi1kbu.qsl.security.AccessControl;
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
public class ParcelEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ParcelService parcels;

    public ParcelEndpoint(AccessControl access, ParcelService parcels) {
        this.access = access;
        this.parcels = parcels;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return routes("/instances/{callsignId}/parcels").and(routes("/parcels"))
            .and(RouterFunctions.route().GET("/instances/{callsignId}/cards/{cardId}/delivery", request -> access.currentActor()
                .flatMap(actor -> parcels.forCard(actor, scope(request), request.pathVariable("cardId")))
                .flatMap(value -> json(HttpStatus.OK, value))).build())
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))));
    }

    private RouterFunction<ServerResponse> routes(String base) {
        return RouterFunctions.route()
            .GET(base + "/audit-pending", request -> listing(request, true))
            .GET(base, request -> listing(request, false))
            .POST(base, request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.CreateParcel.class)
                .flatMap(input -> parcels.create(actor, scope(request), input))).flatMap(value -> json(HttpStatus.CREATED, value)))
            .GET(base + "/{parcelId}", request -> access.currentActor()
                .flatMap(actor -> parcels.get(actor, scope(request), id(request))).flatMap(value -> json(HttpStatus.OK, value)))
            .PUT(base + "/{parcelId}", request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.EditParcel.class)
                .flatMap(input -> parcels.edit(actor, scope(request), id(request), input))).flatMap(value -> json(HttpStatus.OK, value)))
            .GET(base + "/{parcelId}/status", request -> access.currentActor()
                .flatMap(actor -> parcels.status(actor, scope(request), id(request))).flatMap(value -> json(HttpStatus.OK, value)))
            .POST(base + "/{parcelId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> parcels.retryAudit(actor, scope(request), id(request))).flatMap(value -> json(HttpStatus.OK, value)))
            .POST(base + "/{parcelId}/add-cards", request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.AddCards.class)
                .flatMap(input -> parcels.addCards(actor, scope(request), id(request), input))).flatMap(value -> json(HttpStatus.OK, value)))
            .POST(base + "/{parcelId}/remove-card", request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.MoveCard.class)
                .flatMap(input -> parcels.removeCard(actor, scope(request), id(request), input))).flatMap(value -> json(HttpStatus.OK, value)))
            .POST(base + "/{parcelId}/recall-card", request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.RecallCard.class)
                .flatMap(input -> parcels.recallCard(actor, scope(request), id(request), input))).flatMap(value -> json(HttpStatus.OK, value)))
            .POST(base + "/{parcelId}/cancel-recall", request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.CancelRecall.class)
                .flatMap(input -> parcels.cancelRecall(actor, scope(request), id(request), input))).flatMap(value -> json(HttpStatus.OK, value)))
            .POST(base + "/{parcelId}/dispatch", request -> access.currentActor().flatMap(actor -> body(request, ParcelModels.DispatchParcel.class)
                .flatMap(input -> parcels.dispatch(actor, scope(request), id(request), input))).flatMap(value -> json(HttpStatus.OK, value)))
            .GET(base + "/{parcelId}/receipt-link", request -> access.currentActor()
                .flatMap(actor -> parcels.link(actor, scope(request), id(request), request.queryParam("groupId")
                    .orElseThrow(() -> InputText.invalid("须指定确认组groupId"))))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .build();
    }

    private Mono<ServerResponse> listing(ServerRequest request, boolean pending) {
        return access.currentActor().flatMap(actor -> parcels.list(actor, scope(request), number(request, "page", 1),
            number(request, "size", 20), request.queryParam("senderId").orElse(null),
            request.queryParam("recipientCallsign").orElse(null), request.queryParam("route").orElse(null),
            bool(request, "dispatched"), request.queryParam("received").orElse(null),
            request.queryParam("from").orElse(null), request.queryParam("to").orElse(null),
            request.queryParam("keyword").orElse(null), pending, request.queryParam("idOrder").orElse(null),
            Boolean.TRUE.equals(bool(request, "eyeballOnly"))))
            .flatMap(value -> json(HttpStatus.OK, value));
    }
    private static Boolean bool(ServerRequest request, String key) {
        var value = request.queryParam(key).orElse(null);
        if (value == null) { return null; }
        if (!value.equals("true") && !value.equals("false")) { throw InputText.invalid(key + "须为true或false"); }
        return Boolean.valueOf(value);
    }

    private static String scope(ServerRequest request) { return request.pathVariables().get("callsignId"); }
    private static String id(ServerRequest request) { return request.pathVariable("parcelId"); }

    private static int number(ServerRequest request, String name, int fallback) {
        try {
            return Integer.parseInt(request.queryParam(name).orElse(Integer.toString(fallback)));
        } catch (NumberFormatException error) {
            throw InputText.invalid(name + "须为整数");
        }
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
