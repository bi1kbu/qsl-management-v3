package com.bi1kbu.qsl.papermail;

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
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class PaperMailEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final PaperMailService service;
    public PaperMailEndpoint(AccessControl access, PaperMailService service) { this.access = access; this.service = service; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String base = "/instances/{callsignId}/paper-mail";
        return RouterFunctions.route()
            .GET("/paper-mail/site-settings", request -> access.currentActor().flatMap(service::getSiteSettings).flatMap(PaperMailEndpoint::json))
            .PUT("/paper-mail/site-settings", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.SiteInput.class)
                .flatMap(input -> service.saveSiteSettings(actor, input))).flatMap(PaperMailEndpoint::json))
            .POST("/paper-mail/site-settings/retry-audit", request -> access.currentActor().flatMap(service::retrySiteAudit).flatMap(PaperMailEndpoint::json))
            .GET(base + "/settings", request -> access.currentActor().flatMap(actor -> service.getSettings(actor, scope(request))).flatMap(PaperMailEndpoint::json))
            .PUT(base + "/settings", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.SettingsInput.class)
                .flatMap(input -> service.saveSettings(actor, scope(request), input))).flatMap(PaperMailEndpoint::json))
            .POST(base + "/settings/retry-audit", request -> access.currentActor().flatMap(actor -> service.retrySettingsAudit(actor, scope(request))).flatMap(PaperMailEndpoint::json))
            .GET(base, request -> access.currentActor().flatMap(actor -> service.list(actor, scope(request),
                page(request, "page", 1), page(request, "size", 20), request.queryParam("sourceId").orElse(null))).flatMap(PaperMailEndpoint::json))
            .GET(base + "/preview", request -> access.currentActor().flatMap(actor -> service.preview(actor, scope(request), scene(request))).flatMap(PaperMailEndpoint::json))
            .POST(base + "/recover", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.RecoverInput.class)
                .flatMap(input -> service.recover(actor, scope(request), input))).then(json(java.util.Map.of("recovered", true))))
            .POST(base + "/batch-send", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.BatchInput.class)
                .flatMap(input -> service.batchSend(actor, scope(request), input))).flatMap(PaperMailEndpoint::json))
            .POST(base + "/test", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.TestInput.class)
                .flatMap(input -> service.test(actor, scope(request), input))).flatMap(PaperMailEndpoint::json))
            .GET(base + "/{id}", request -> access.currentActor().flatMap(actor -> service.get(actor, scope(request), id(request))).flatMap(PaperMailEndpoint::json))
            .POST(base + "/{id}/send", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.Change.class)
                .flatMap(input -> service.send(actor, scope(request), id(request), input))).flatMap(PaperMailEndpoint::json))
            .POST(base + "/{id}/skip", request -> access.currentActor().flatMap(actor -> body(request, PaperMailModels.Change.class)
                .flatMap(input -> service.skip(actor, scope(request), id(request), input))).flatMap(PaperMailEndpoint::json))
            .POST(base + "/{id}/retry-audit", request -> access.currentActor().flatMap(actor -> service.retryAudit(actor, scope(request), id(request))).flatMap(PaperMailEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
    private static String scope(ServerRequest request) { return request.pathVariable("callsignId"); }
    private static String id(ServerRequest request) { return request.pathVariable("id"); }
    private static PaperMailEvent.Scene scene(ServerRequest request) {
        try { return PaperMailEvent.Scene.valueOf(request.queryParam("scene").orElse("")); }
        catch (IllegalArgumentException error) { throw InputText.invalid("须选择制卡、投递或本站收卡场景"); }
    }
    private static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数须为整数"); }
    }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
