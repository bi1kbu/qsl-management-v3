package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.callsign.ActivityModels;
import com.bi1kbu.qsl.callsign.ActivityService;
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
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class ActivityEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final ActivityService activities;
    private final SharedContestPresetService presets;

    public ActivityEndpoint(AccessControl access, ActivityService activities, SharedContestPresetService presets) {
        this.access = access;
        this.activities = activities;
        this.presets = presets;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/activities";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> activities.list(actor,
                    scope(request), request.queryParam("query").orElse(null), deleted(request),
                    number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path, request -> access.currentActor().flatMap(actor -> body(request, ActivityModels.Input.class)
                    .flatMap(input -> activities.create(actor, scope(request), input)))
                .flatMap(value -> json(HttpStatus.CREATED, value)))
            .GET(path + "/contest-presets", request -> access.currentActor().flatMap(actor ->
                    presets.listForActivity(actor, scope(request), number(request, "page", 1), number(request, "size", 20)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .GET(path + "/{id}", request -> access.currentActor()
                .flatMap(actor -> activities.get(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .PUT(path + "/{id}", request -> access.currentActor().flatMap(actor -> body(request, ActivityModels.Input.class)
                    .flatMap(input -> activities.edit(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path + "/{id}/state", request -> access.currentActor().flatMap(actor -> body(request, StateBody.class)
                    .flatMap(input -> activities.state(actor, scope(request), request.pathVariable("id"), input.input())))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> activities.retryAudit(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK, value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(error.getStatusCode().value(),
                    new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }

    private static boolean deleted(ServerRequest request) {
        String value = request.queryParam("deleted").orElse("false");
        if (!value.equals("true") && !value.equals("false")) { throw InputText.invalid("deleted 必须是true或false"); }
        return Boolean.parseBoolean(value);
    }

    private static int number(ServerRequest request, String name, int fallback) {
        final int value;
        try { value = request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid(name + " 必须是整数"); }
        if (value < 1 || (name.equals("size") && value > 100)) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
        return value;
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("请求内容格式无效，请核对字段类型和UTC日期时间"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(HttpStatus status, Object value) { return json(status.value(), value); }

    private static Mono<ServerResponse> json(int status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }

    private record StateBody(@JsonDeserialize(using = IntegerInput.class) Long version, Boolean deleted) {
        ActivityModels.State input() {
            if (deleted == null) { throw InputText.invalid("deleted 不能为空"); }
            return new ActivityModels.State(version, deleted);
        }
    }
}
