package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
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
public class TeamMailEndpoint implements CustomEndpoint {
    private final SelfProfileAccounts accounts;
    private final TeamMailService service;
    public TeamMailEndpoint(SelfProfileAccounts accounts, TeamMailService service) { this.accounts = accounts; this.service = service; }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        return RouterFunctions.route()
            .GET("/team-mail/capabilities", request -> accounts.current().flatMap(service::capabilities).flatMap(TeamMailEndpoint::json))
            .GET("/team-mail/recipients", request -> accounts.current().flatMap(account -> service.recipients(account,
                request.queryParam("query").orElse(null))).flatMap(TeamMailEndpoint::json))
            .POST("/team-mail/preview", request -> accounts.current().flatMap(account -> body(request, TeamMailModels.PreviewInput.class)
                .flatMap(input -> service.preview(account, input))).flatMap(TeamMailEndpoint::json))
            .GET("/team-mail-templates", request -> accounts.current().flatMap(account -> service.templates(account,
                page(request, "page", 1), page(request, "size", 20), enabled(request))).flatMap(TeamMailEndpoint::json))
            .POST("/team-mail-templates", request -> accounts.current().flatMap(account -> body(request, TeamMailModels.TemplateInput.class)
                .flatMap(input -> service.createTemplate(account, input))).flatMap(TeamMailEndpoint::json))
            .GET("/team-mail-templates/{id}", request -> accounts.current().flatMap(account -> service.template(account, id(request))).flatMap(TeamMailEndpoint::json))
            .PUT("/team-mail-templates/{id}", request -> accounts.current().flatMap(account -> body(request, TeamMailModels.TemplateInput.class)
                .flatMap(input -> service.updateTemplate(account, id(request), input))).flatMap(TeamMailEndpoint::json))
            .POST("/team-mail-templates/{id}/retry-audit", request -> accounts.current()
                .flatMap(account -> service.retryTemplateAudit(account, id(request))).flatMap(TeamMailEndpoint::json))
            .GET("/team-mail-messages", request -> accounts.current().flatMap(account -> service.messages(account,
                page(request, "page", 1), page(request, "size", 20))).flatMap(TeamMailEndpoint::json))
            .POST("/team-mail-messages", request -> accounts.current().flatMap(account -> body(request, TeamMailModels.SendInput.class)
                .flatMap(input -> service.send(account, input))).flatMap(TeamMailEndpoint::json))
            .GET("/team-mail-messages/{id}", request -> accounts.current().flatMap(account -> service.message(account, id(request))).flatMap(TeamMailEndpoint::json))
            .POST("/team-mail-messages/{id}/retry-audit", request -> accounts.current()
                .flatMap(account -> service.retryMessageAudit(account, id(request))).flatMap(TeamMailEndpoint::json))
            .GET("/team-mail-requests/{requestId}", request -> accounts.current()
                .flatMap(account -> service.request(account, request.pathVariable("requestId"))).flatMap(TeamMailEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class,
                error -> ServerResponse.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
                    .bodyValue(new ApiModels.Error(error.getStatusCode().value(), error.getReason()))))
            .build();
    }
    private static String id(ServerRequest request) { return request.pathVariable("id"); }
    private static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数须为整数"); }
    }
    private static Boolean enabled(ServerRequest request) {
        String value = request.queryParam("enabled").orElse(null);
        if (value == null) { return null; }
        if (value.equals("true")) { return true; }
        if (value.equals("false")) { return false; }
        throw InputText.invalid("启用状态须为 true 或 false");
    }
    private static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store").bodyValue(value);
    }
}
