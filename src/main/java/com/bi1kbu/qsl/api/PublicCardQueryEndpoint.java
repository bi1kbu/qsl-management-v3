package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.application.PublicCardQueryService;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.function.Supplier;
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
public class PublicCardQueryEndpoint implements CustomEndpoint {
    private final PublicCardQueryService queries;
    // Both reads share one visitor budget, independent of other features.
    private final ApplicationPublicRateLimits limits = new ApplicationPublicRateLimits(RateLimiterRegistry.ofDefaults());

    public PublicCardQueryEndpoint(PublicCardQueryService queries) { this.queries = queries; }

    public record Entry(String callsignId) { }

    public record Records(String callsignId, String call,
                          @JsonDeserialize(using = IntegerInput.class) Long qsoPage,
                          @JsonDeserialize(using = IntegerInput.class) Long cardPage,
                          @JsonDeserialize(using = IntegerInput.class) Long size) { }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/public-card-query/entry", request -> read(request, () -> body(request, Entry.class)
                .flatMap(input -> queries.entry(input.callsignId()))))
            .POST("/public-card-query/records", request -> read(request, () -> body(request, Records.class)
                .flatMap(input -> queries.records(input.callsignId(), input.call(),
                    positive(input.qsoPage(), 1, Integer.MAX_VALUE), positive(input.cardPage(), 1, Integer.MAX_VALUE),
                    positive(input.size(), 20, 100)))))
            .build();
    }

    private Mono<ServerResponse> read(ServerRequest request, Supplier<Mono<?>> query) {
        return Mono.defer(() -> {
            limits.requireQuery(PublicRequestSource.of(request));
            return query.get().switchIfEmpty(Mono.error(new IllegalStateException("卡片查询未返回结果")))
                .flatMap(value -> response(200).bodyValue(value));
        }).onErrorResume(error -> {
            int status = error instanceof ResponseStatusException failure ? failure.getStatusCode().value() : 503;
            String message = switch (status) {
                case 400, 404, 429 -> ((ResponseStatusException) error).getReason();
                case 415 -> "请使用 JSON 提交查询条件";
                default -> "暂时无法读取卡片查询资料，请稍后重试";
            };
            var response = response(status);
            if (status == 429) { response.header("Retry-After", "60"); }
            return response.bodyValue(new ApiModels.Error(status, message));
        });
    }

    private static int positive(Long input, int fallback, int limit) {
        if (input == null) { return fallback; }
        if (input < 1 || input > limit) { throw InputText.invalid("页码须大于 0，每页条数须为 1–100"); }
        return input.intValue();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("查询字段或格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供查询条件")));
    }

    private static ServerResponse.BodyBuilder response(int status) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
    }

    @PreDestroy
    public void stop() { limits.close(); }
}
