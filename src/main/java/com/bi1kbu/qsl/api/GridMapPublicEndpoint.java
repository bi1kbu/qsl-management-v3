package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.callsign.GridMapQueryService;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class GridMapPublicEndpoint implements CustomEndpoint {
    private final GridMapQueryService queries;
    // 独立注册表确保地图30次/分钟预算不会耗用申请接口的额度。
    private final ApplicationPublicRateLimits limits = new ApplicationPublicRateLimits(RateLimiterRegistry.ofDefaults());

    public GridMapPublicEndpoint(GridMapQueryService queries) { this.queries = queries; }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route().GET("/public-grid-map", request -> Mono.defer(() -> {
            limits.requireQuery(PublicRequestSource.of(request));
            return queries.query(request.queryParam("callsign").orElse(null))
                .switchIfEmpty(Mono.error(new IllegalStateException("网格聚合未返回结果")))
                .flatMap(value -> response(200).bodyValue(value));
        }).onErrorResume(error -> {
            int status = error instanceof ResponseStatusException failure ? failure.getStatusCode().value() : 503;
            String message = error instanceof ResponseStatusException failure && status != 503
                && failure.getReason() != null ? failure.getReason() : "地图数据暂不可用，请稍后重试";
            var response = response(status);
            if (status == 429) { response.header("Retry-After", "60"); }
            return response.bodyValue(new ApiModels.Error(status, message));
        })).build();
    }

    private static ServerResponse.BodyBuilder response(int status) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
    }

    @PreDestroy
    public void stop() { limits.close(); }
}
