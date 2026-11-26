package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import java.util.function.Function;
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
public class InvitationEndpoint implements CustomEndpoint {
    private final SelfProfileAccounts accounts;
    private final SelfProfileWriteGuard guard;
    private final InvitationService invitations;
    public InvitationEndpoint(SelfProfileAccounts accounts, SelfProfileWriteGuard guard, InvitationService invitations) {
        this.accounts = accounts; this.guard = guard; this.invitations = invitations;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("uc.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/registration-invitations";
        return RouterFunctions.route()
            .GET(path, request -> accounts.current().flatMap(account -> invitations.list(account,
                page(request, "page", 1), page(request, "size", 20))).flatMap(InvitationEndpoint::json))
            .POST(path, request -> write(request, account -> body(request, InvitationModels.Issue.class)
                .flatMap(input -> invitations.issue(account, input))))
            .POST(path + "/{id}/revoke", request -> write(request, account -> body(request, InvitationModels.Revision.class)
                .flatMap(input -> invitations.revoke(account, request.pathVariable("id"), input))))
            .POST(path + "/{id}/retry-audit", request -> write(request, account -> invitations.retryAudit(account, request.pathVariable("id"))))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class, InvitationEndpoint::error))
            .build();
    }
    private Mono<ServerResponse> write(ServerRequest request, Function<Account, Mono<InvitationModels.View>> action) {
        return accounts.current().flatMap(account -> guard.check(request).then(Mono.defer(() -> action.apply(account))))
            .flatMap(InvitationEndpoint::json);
    }
    static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    private static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数须为整数"); }
    }
    static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
            .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff").bodyValue(value);
    }
    static Mono<ServerResponse> error(ResponseStatusException failure) {
        return ServerResponse.status(failure.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
            .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
            .bodyValue(new ApiModels.Error(failure.getStatusCode().value(), failure.getReason()));
    }
}
