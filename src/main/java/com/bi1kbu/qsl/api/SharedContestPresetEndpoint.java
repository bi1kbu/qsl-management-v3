package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.callsign.SharedContestPresetService;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class SharedContestPresetEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final SharedContestPresetService presets;

    public SharedContestPresetEndpoint(AccessControl access, SharedContestPresetService presets) {
        this.access = access;
        this.presets = presets;
    }

    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/shared-contest-presets";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> presets.list(actor,
                number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path, request -> access.currentActor().flatMap(actor -> body(request).flatMap(input -> presets.create(actor, input)))
                .flatMap(value -> json(HttpStatus.CREATED, value)))
            .PUT(path + "/{id}", request -> access.currentActor().flatMap(actor -> body(request)
                .flatMap(input -> presets.edit(actor, request.pathVariable("id"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor().flatMap(actor -> presets.retryAudit(actor, request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static Mono<SharedContestPresetService.Input> body(ServerRequest request) {
        return request.bodyToMono(SharedContestPresetService.Input.class)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求内容格式无效，请核对预设字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static int number(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid(name + " 必须是整数"); }
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
