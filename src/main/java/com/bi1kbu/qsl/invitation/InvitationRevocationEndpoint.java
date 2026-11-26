package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.endpoint.CustomEndpoint;
import run.halo.app.extension.GroupVersion;

@Component
public class InvitationRevocationEndpoint implements CustomEndpoint {
    private final SelfProfileAccounts accounts;
    private final SelfProfileWriteGuard guard;
    private final InvitationRevocationCommands commands;
    public InvitationRevocationEndpoint(SelfProfileAccounts accounts, SelfProfileWriteGuard guard, InvitationRevocationCommands commands) {
        this.accounts = accounts; this.guard = guard; this.commands = commands;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/profile-invitation-revocations";
        return RouterFunctions.route()
            .GET(path, request -> accounts.current().flatMap(actor -> commands.list(actor,
                request.queryParam("username").orElse(null), createdAt(request), page(request, "page", 1), page(request, "size", 20)))
                .flatMap(InvitationEndpoint::json))
            .GET(path + "/{id}", request -> accounts.current().flatMap(actor -> commands.get(actor, request.pathVariable("id")))
                .flatMap(InvitationEndpoint::json))
            .POST(path, request -> accounts.current().flatMap(actor -> guard.check(request)
                .then(InvitationEndpoint.body(request, InvitationRevocationCommands.Create.class)).flatMap(input -> commands.create(actor, input)))
                .flatMap(InvitationEndpoint::json))
            .POST(path + "/{id}/continue", request -> accounts.current().flatMap(actor -> guard.check(request)
                .then(commands.continueCommand(actor, request.pathVariable("id")))).flatMap(InvitationEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class, InvitationEndpoint::error)).build();
    }
    private static Instant createdAt(ServerRequest request) {
        try { return Instant.parse(request.queryParam("accountCreatedAt").orElse("")); }
        catch (DateTimeParseException error) { throw InputText.invalid("须提供原账号创建时间"); }
    }
    private static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数须为整数"); }
    }
}
