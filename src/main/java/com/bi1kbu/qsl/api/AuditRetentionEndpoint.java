package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.audit.AuditRetentionModels;
import com.bi1kbu.qsl.audit.AuditRetentionService;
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
public class AuditRetentionEndpoint implements CustomEndpoint {
    private final AccessControl access;
    private final AuditRetentionService retention;

    public AuditRetentionEndpoint(AccessControl access, AuditRetentionService retention) {
        this.access = access;
        this.retention = retention;
    }

    @Override
    public GroupVersion groupVersion() {
        return new GroupVersion("console.api.qsl.halo.run", "v1alpha1");
    }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/audit/retention", request -> access.currentActor().flatMap(retention::get).flatMap(this::json))
            .POST("/audit/retention/preview", request -> access.currentActor().flatMap(actor ->
                body(request, AuditRetentionModels.Policy.class).flatMap(input -> retention.preview(actor, input)))
                .flatMap(this::json))
            .PUT("/audit/retention", request -> access.currentActor().flatMap(actor ->
                body(request, AuditRetentionModels.Edit.class).flatMap(input -> retention.save(actor, input)))
                .flatMap(this::json))
            .POST("/audit/retention/retry-audit", request -> access.currentActor()
                .flatMap(retention::retryAudit).flatMap(this::json))
            .POST("/audit/retention/cleanup", request -> access.currentActor().flatMap(actor ->
                body(request, AuditRetentionModels.CleanupRequest.class).flatMap(input -> retention.cleanup(actor, input)))
                .flatMap(this::json))
            .filter((request, next) -> next.handle(request).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("保留策略字段格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }

    private Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").bodyValue(value);
    }
}
