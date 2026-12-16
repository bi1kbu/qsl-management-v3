package com.bi1kbu.qsl.report;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.security.AccessControl;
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
public class CardFlowReportEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CardFlowReportService reports;

    public CardFlowReportEndpoint(AccessControl access, CardFlowReportService reports) {
        this.access = access;
        this.reports = reports;
    }

    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/instances/{callsignId}/card-flow-report", request -> access.currentActor().flatMap(actor ->
                reports.get(actor, request.pathVariable("callsignId"), request.queryParam("from").orElse(null),
                    request.queryParam("to").orElse(null)))
                .flatMap(report -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(report)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
}
