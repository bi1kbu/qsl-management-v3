package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.callsign.CallsignGovernanceService;
import com.bi1kbu.qsl.callsign.GovernanceModels;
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
public class GovernanceEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final CallsignGovernanceService governance;

    public GovernanceEndpoint(AccessControl access, CallsignGovernanceService governance) {
        this.access = access;
        this.governance = governance;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/instance-governance", request -> access.currentActor()
                .flatMap(governance::list).flatMap(value -> json(value)))
            .GET("/instance-governance/{callsignId}", request -> access.currentActor()
                .flatMap(actor -> governance.get(actor, scope(request))).flatMap(value -> json(value)))
            .POST("/instance-governance/{callsignId}/owner-target", request -> access.currentActor()
                .flatMap(actor -> body(request, GovernanceModels.TargetRequest.class)
                    .flatMap(input -> governance.target(actor, scope(request), input.username())))
                .flatMap(value -> json(value)))
            .PUT("/instance-governance/{callsignId}/owner", request -> access.currentActor()
                .flatMap(actor -> body(request, GovernanceModels.OwnerChange.class)
                    .flatMap(input -> governance.changeOwner(actor, scope(request), input)))
                .flatMap(value -> json(value)))
            .PUT("/instance-governance/{callsignId}/block", request -> access.currentActor()
                .flatMap(actor -> body(request, GovernanceModels.BlockChange.class)
                    .flatMap(input -> governance.setBlocked(actor, scope(request), input)))
                .flatMap(value -> json(value)))
            .POST("/instance-governance/{callsignId}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> governance.retryAudit(actor, scope(request)))
                .flatMap(value -> json(value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> ServerResponse.status(error.getStatusCode())
                    .contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
