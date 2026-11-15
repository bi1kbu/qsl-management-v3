package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationSiteSettingsService;
import com.bi1kbu.qsl.security.AccessControl;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

/** Superuser-only site selection; ordinary instance settings keep their existing endpoint. */
@Component
public class ApplicationSiteSettingsEndpoint implements CustomEndpoint {
    private static final String PATH = "/application-site-settings";
    private final AccessControl access;
    private final ApplicationSiteSettingsService settings;

    public ApplicationSiteSettingsEndpoint(AccessControl access, ApplicationSiteSettingsService settings) {
        this.access = access;
        this.settings = settings;
    }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET(PATH, request -> json(access.currentActor().flatMap(settings::get)))
            .PUT(PATH, request -> json(access.currentActor().flatMap(actor ->
                request.bodyToMono(ApplicationSiteSettingsService.Edit.class)
                    .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求格式无效，请核对字段类型"))
                    .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")))
                    .flatMap(input -> settings.save(actor, input)))))
            .POST(PATH + "/retry-audit", request -> json(access.currentActor().flatMap(settings::retryAudit)))
            .filter((request, next) -> Mono.defer(() -> next.handle(request))
                .onErrorResume(ResponseStatusException.class, failure -> error(failure.getStatusCode().value(),
                    failure.getReason() == null ? "请求无效" : failure.getReason()))
                .onErrorResume(failure -> error(503, "全站申请设置暂不可用，请重新读取原设置核对")))
            .build();
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.switchIfEmpty(Mono.error(new IllegalStateException("Site settings returned no result")))
            .flatMap(value -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store").bodyValue(value));
    }

    private static Mono<ServerResponse> error(int status, String message) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(new ApiModels.Error(status, message));
    }
}
