package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationSettingsService;
import com.bi1kbu.qsl.application.CardApplication;
import com.bi1kbu.qsl.application.PublicApplicationEntryService;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.reference.PublicBureauDirectory;
import com.bi1kbu.qsl.application.PublicQsoQueryService;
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

/** Visitor reads use explicit, whitelisted projections rather than raw Extension resources. */
@Component
public class ApplicationPublicQueryEndpoint implements CustomEndpoint {
    private final PublicApplicationEntryService entry;
    private final PublicQsoQueryService queries;
    private final PublicBureauDirectory bureaus;
    private final ApplicationSettingsService settings;

    public ApplicationPublicQueryEndpoint(PublicApplicationEntryService entry, PublicQsoQueryService queries,
                                           PublicBureauDirectory bureaus, ApplicationSettingsService settings) {
        this.entry = entry;
        this.queries = queries;
        this.bureaus = bureaus;
        this.settings = settings;
    }

    public record Entry(String callsignId, CardApplication.Kind kind) { }
    public record OnlineCallsign(String callsignId, String call) { }
    public record OnlineCallsignView(boolean requiresSubject) { }
    public record Qsos(String callsignId, String call,
                       @JsonDeserialize(using = IntegerInput.class) Long page,
                       @JsonDeserialize(using = IntegerInput.class) Long size) { }
    public record Bureaus(String callsignId, CardApplication.Kind kind, String query,
                          @JsonDeserialize(using = IntegerInput.class) Long page,
                          @JsonDeserialize(using = IntegerInput.class) Long size) { }

    @Override
    public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }

    @Override
    public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .POST("/public-applications/entry", request -> json(body(request, Entry.class)
                .flatMap(input -> entry.entry(input.callsignId(), input.kind()))))
            .POST("/public-applications/online-callsign", request -> json(body(request, OnlineCallsign.class)
                .flatMap(input -> {
                    String scope = InputText.required(input.callsignId(), "实例编号", 128);
                    String call = InputText.required(input.call(), "本次换卡使用的呼号", 64);
                    return settings.requireOpen(scope, ApplicationSettingsService.Kind.EYEBALL)
                        .map(open -> new OnlineCallsignView(CallsignSubject.suggestion(call) == null));
                })))
            .POST("/public-applications/qsos", request -> json(body(request, Qsos.class)
                .flatMap(input -> {
                    int page = number(input.page(), 1, Integer.MAX_VALUE), size = number(input.size(), 20, 100);
                    return request.queryParam("order")
                        .map(order -> queries.query(input.callsignId(), input.call(), page, size, order))
                        .orElseGet(() -> queries.query(input.callsignId(), input.call(), page, size));
                })))
            .POST("/public-applications/designs", request -> json(body(request, Entry.class)
                .flatMap(input -> queries.designs(input.callsignId(), input.kind()))))
            .POST("/public-applications/bureaus", request -> json(body(request, Bureaus.class)
                .flatMap(input -> {
                    if (input.kind() == null) { return Mono.error(InputText.invalid("须明确申请类型")); }
                    String scope = InputText.required(input.callsignId(), "实例编号", 128);
                    var kind = input.kind() == CardApplication.Kind.QSL
                        ? ApplicationSettingsService.Kind.QSL : ApplicationSettingsService.Kind.EYEBALL;
                    int page = number(input.page(), 1, Integer.MAX_VALUE);
                    int size = number(input.size(), 20, 100);
                    return settings.requireOpen(scope, kind).then(Mono.defer(() -> bureaus.query(page, size, input.query())));
                })))
            .build();
    }

    private static int number(Long value, int fallback, int limit) {
        if (value == null) { return fallback; }
        if (value < 1 || value > limit) { throw InputText.invalid("页码须大于0，每页条数须为1–100"); }
        return value.intValue();
    }

    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type)
            .onErrorMap(ServerWebInputException.class, error -> InputText.invalid("查询字段或格式无效"))
            .switchIfEmpty(Mono.error(InputText.invalid("请提供查询条件")));
    }

    private static Mono<ServerResponse> json(Mono<?> result) {
        return result.flatMap(value -> response(200).bodyValue(value)).onErrorResume(error -> {
            int status = error instanceof ResponseStatusException e ? e.getStatusCode().value() : 503;
            String message = error instanceof ResponseStatusException e && (status == 400 || status == 404)
                && e.getReason() != null ? e.getReason() : "暂时无法读取，请稍后重试";
            return response(status).bodyValue(new ApiModels.Error(status, message));
        });
    }

    private static ServerResponse.BodyBuilder response(int status) {
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .header("X-Content-Type-Options", "nosniff");
    }
}
