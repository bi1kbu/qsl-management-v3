package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.printing.PrintAccess;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class PrintParcelEndpoint implements CustomEndpoint {
    private static final String BASE = "/print-instances/{callsignId}";
    private final PrintAccess access;
    private final PrintParcelService parcels;

    public PrintParcelEndpoint(PrintAccess access, PrintParcelService parcels) {
        this.access = access;
        this.parcels = parcels;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET(BASE + "/parcels", request -> PrintAccess.respond(access.currentActor().flatMap(actor ->
                parcels.list(actor, request.pathVariable("callsignId"),
                    request.queryParam("keyword").orElse(null), request.queryParam("route").orElse(null),
                    PrintAccess.page(request), PrintAccess.size(request)))))
            .GET(BASE + "/parcels/{parcelId}", request -> PrintAccess.respond(access.currentActor().flatMap(actor ->
                parcels.get(actor, request.pathVariable("callsignId"), PrintAccess.id(request.pathVariable("parcelId"))))))
            .GET(BASE + "/envelopes", request -> PrintAccess.respond(access.currentActor().flatMap(actor ->
                parcels.envelopes(actor, request.pathVariable("callsignId"), PrintAccess.ids(request)))))
            .build();
    }
}
