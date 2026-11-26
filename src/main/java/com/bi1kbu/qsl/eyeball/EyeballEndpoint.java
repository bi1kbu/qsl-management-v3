package com.bi1kbu.qsl.eyeball;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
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
public class EyeballEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final EyeballService exchanges;

    public EyeballEndpoint(AccessControl access, EyeballService exchanges) {
        this.access = access;
        this.exchanges = exchanges;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/eyeball-exchanges";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> exchanges.list(actor,
                    scope(request), number(request, "page", 1), number(request, "size", 20), kind(request), request.queryParam("idOrder").orElse(null)))
                .flatMap(value -> json(HttpStatus.OK.value(), value)))
            .POST(path, request -> access.currentActor().flatMap(actor -> body(request, EyeballModels.Create.class)
                    .flatMap(input -> exchanges.create(actor, scope(request), input)))
                .flatMap(value -> json(HttpStatus.CREATED.value(), value)))
            .GET(path + "/{id}", request -> access.currentActor()
                .flatMap(actor -> exchanges.get(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK.value(), value)))
            .GET(path + "/{id}/status", request -> access.currentActor()
                .flatMap(actor -> exchanges.status(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK.value(), value)))
            .PUT(path + "/{id}", request -> access.currentActor().flatMap(actor -> body(request, EyeballModels.Edit.class)
                    .flatMap(input -> exchanges.edit(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(value -> json(HttpStatus.OK.value(), value)))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor()
                .flatMap(actor -> exchanges.retryAudit(actor, scope(request), request.pathVariable("id")))
                .flatMap(value -> json(HttpStatus.OK.value(), value)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> json(error.getStatusCode().value(),
                    new ApiModels.Error(error.getStatusCode().value(),
                        error.getReason() == null ? "请求无效" : error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }

    private static EyeballExchange.Kind kind(ServerRequest request) {
        String raw = request.queryParam("kind").orElse(null);
        if (raw == null) { return null; }
        try { return EyeballExchange.Kind.valueOf(raw); }
        catch (IllegalArgumentException error) { throw InputText.invalid("kind须为ONLINE或OFFLINE"); }
    }

    private static int number(ServerRequest request, String name, int fallback) {
        final int value;
        try { value = request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid(name + " 必须是整数"); }
        if (value < 1 || (name.equals("size") && value > 100)) {
            throw InputText.invalid("页码须大于0，每页条数须为1–100");
        }
        return value;
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
                error -> InputText.invalid("请求内容格式无效，请核对字段类型和UTC日期时间"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private static Mono<ServerResponse> json(int status, Object value) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
