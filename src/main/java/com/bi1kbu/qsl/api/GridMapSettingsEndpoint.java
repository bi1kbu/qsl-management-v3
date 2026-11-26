package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.callsign.GridMapSettingsService;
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
public class GridMapSettingsEndpoint implements CustomEndpoint {
    private static final String INSTANCE = "/instances/{callsignId}/grid-map-settings";
    private static final String SITE = "/grid-map-site-settings";
    private final AccessControl access;
    private final GridMapSettingsService settings;
    private final ApplicationSiteSettingsService site;

    public GridMapSettingsEndpoint(AccessControl access, GridMapSettingsService settings, ApplicationSiteSettingsService site) {
        this.access = access;
        this.settings = settings;
        this.site = site;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET(INSTANCE, request -> json(access.currentActor()
                .flatMap(actor -> settings.get(actor, request.pathVariable("callsignId")))))
            .PUT(INSTANCE, request -> json(access.currentActor().flatMap(actor -> body(request, GridMapSettingsService.Edit.class)
                .flatMap(input -> settings.save(actor, request.pathVariable("callsignId"), input)))))
            .POST(INSTANCE + "/retry-audit", request -> json(access.currentActor()
                .flatMap(actor -> settings.retryAudit(actor, request.pathVariable("callsignId")))))
            .GET(SITE, request -> json(access.currentActor().flatMap(site::getGridMap)))
            .PUT(SITE, request -> json(access.currentActor().flatMap(actor -> body(request, ApplicationSiteSettingsService.GridMapEdit.class)
                .flatMap(input -> site.saveGridMap(actor, input)))))
            .POST(SITE + "/retry-audit", request -> json(access.currentActor().flatMap(site::retryGridMapAudit)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, error -> error(error.getStatusCode().value(),
                    error.getReason() == null ? "地图设置请求无效" : error.getReason()))
                .onErrorResume(error -> error(503, "地图设置暂不可用，请重新读取核对")))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求字段或格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供设置内容")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.switchIfEmpty(Mono.error(new IllegalStateException("地图设置未返回结果")))
            .flatMap(value -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").bodyValue(value));
    }

    private static Mono<ServerResponse> error(int status, String message) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(status, message));
    }
}
