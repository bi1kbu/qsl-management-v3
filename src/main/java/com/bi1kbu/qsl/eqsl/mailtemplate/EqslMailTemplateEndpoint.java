package com.bi1kbu.qsl.eqsl.mailtemplate;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.eqsl.template.EqslTemplateJson;
import com.bi1kbu.qsl.security.AccessControl;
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
public class EqslMailTemplateEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final EqslMailTemplateService service;

    public EqslMailTemplateEndpoint(AccessControl access, EqslMailTemplateService service) { this.access = access; this.service = service; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/instances/{callsignId}/eqsl-mail-templates";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(actor -> service.list(actor, scope(request),
                page(request, "page", 1), page(request, "size", 20), request.queryParam("keyword").orElse(null)))
                .flatMap(EqslMailTemplateEndpoint::json))
            .POST(path, request -> access.currentActor().flatMap(actor -> body(request, EqslMailTemplateModels.Create.class)
                .flatMap(input -> service.create(actor, scope(request), input))).flatMap(EqslMailTemplateEndpoint::json))
            .POST(path + "/preview", request -> access.currentActor().flatMap(actor -> body(request, EqslMailTemplateModels.Preview.class)
                .flatMap(input -> service.preview(actor, scope(request), input))).flatMap(EqslMailTemplateEndpoint::json))
            .POST(path + "/validate-json", request -> access.currentActor().flatMap(actor -> EqslTemplateJson.body(request)
                .flatMap(text -> service.validateJson(actor, scope(request), text))).flatMap(EqslMailTemplateEndpoint::json))
            .GET(path + "/{id}", request -> access.currentActor().flatMap(actor ->
                service.get(actor, scope(request), request.pathVariable("id"))).flatMap(EqslMailTemplateEndpoint::json))
            .PUT(path + "/{id}", request -> access.currentActor().flatMap(actor -> body(request, EqslMailTemplateModels.Update.class)
                .flatMap(input -> service.update(actor, scope(request), request.pathVariable("id"), input)))
                .flatMap(EqslMailTemplateEndpoint::json))
            .POST(path + "/{id}/retry-audit", request -> access.currentActor().flatMap(actor ->
                service.retryAudit(actor, scope(request), request.pathVariable("id"))).flatMap(EqslMailTemplateEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static int page(ServerRequest request, String key, int fallback) {
        try { return request.queryParam(key).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数须为整数"); }
    }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
            error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
