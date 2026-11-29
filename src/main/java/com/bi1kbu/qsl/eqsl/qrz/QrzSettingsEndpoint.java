package com.bi1kbu.qsl.eqsl.qrz;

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
public class QrzSettingsEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final QrzSettingsService service;
    public QrzSettingsEndpoint(AccessControl access, QrzSettingsService service) { this.access = access; this.service = service; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/qrz-settings";
        String session = "/qrz-web-session";
        return RouterFunctions.route()
            .GET(path, request -> access.currentActor().flatMap(service::get).flatMap(QrzSettingsEndpoint::json))
            .PUT(path, request -> access.currentActor().flatMap(actor -> body(request, QrzSettingsModels.Update.class)
                .flatMap(input -> service.update(actor, input))).flatMap(QrzSettingsEndpoint::json))
            .POST(path + "/retry-audit", request -> access.currentActor().flatMap(service::retryAudit)
                .flatMap(QrzSettingsEndpoint::json))
            .GET(session, request -> access.currentActor().flatMap(service::webSession).flatMap(QrzSettingsEndpoint::json))
            .PUT(session, request -> access.currentActor().flatMap(actor -> body(request, QrzSettingsModels.WebUpdate.class)
                .flatMap(input -> service.updateWebSession(actor, input))).flatMap(QrzSettingsEndpoint::json))
            .POST("/qrz-web-session-retry-audit", request -> access.currentActor().flatMap(service::retryWebAudit)
                .flatMap(QrzSettingsEndpoint::json))
            .POST("/qrz-email-candidates", request -> access.currentActor()
                .flatMap(actor -> body(request, QrzSettingsModels.Query.class).flatMap(input -> service.lookup(actor, input)))
                .flatMap(QrzSettingsEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store").bodyValue(QrzSettingsService.webSessionExpired(error)
                        ? new WebSessionError(error.getStatusCode().value(), error.getReason(), "QRZ_WEB_SESSION_EXPIRED")
                        : new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private record WebSessionError(int status, String message, String code) { }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class,
            error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
