package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import java.util.function.Function;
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
public class ProfileClaimEndpoint implements CustomEndpoint {
    private final SelfProfileAccounts accounts;
    private final SelfProfileWriteGuard guard;
    private final ProfileClaimService claims;
    private final SelfProfileSettingsService settings;
    public ProfileClaimEndpoint(SelfProfileAccounts accounts, SelfProfileWriteGuard guard, ProfileClaimService claims, SelfProfileSettingsService settings) {
        this.accounts = accounts; this.guard = guard; this.claims = claims; this.settings = settings;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("console.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/profile-claims";
        return RouterFunctions.route()
            .GET(path, request -> accounts.current().flatMap(account -> claims.reviews(account, request.queryParam("state").orElse(null),
                SelfProfileEndpoint.page(request, "page", 1), SelfProfileEndpoint.page(request, "size", 20))).flatMap(SelfProfileEndpoint::json))
            .GET(path + "/{id}", request -> accounts.current().flatMap(account -> claims.reviewGet(account, request.pathVariable("id"))).flatMap(SelfProfileEndpoint::json))
            .POST(path + "/{id}/approve", request -> write(request, account -> SelfProfileEndpoint.body(request, SelfProfileModels.Decision.class)
                .flatMap(input -> claims.approve(account, request.pathVariable("id"), input))))
            .POST(path + "/{id}/reject", request -> write(request, account -> SelfProfileEndpoint.body(request, SelfProfileModels.Decision.class)
                .flatMap(input -> claims.reject(account, request.pathVariable("id"), input))))
            .POST(path + "/{id}/revoke", request -> write(request, account -> SelfProfileEndpoint.body(request, SelfProfileModels.Decision.class)
                .flatMap(input -> claims.revoke(account, request.pathVariable("id"), input))))
            .POST(path + "/{id}/retry-audit", request -> write(request, account -> claims.retryReviewAudit(account, request.pathVariable("id"))))
            .GET("/self-profile-settings", request -> accounts.current().flatMap(settings::get).flatMap(SelfProfileEndpoint::json))
            .PUT("/self-profile-settings", request -> write(request, account -> SelfProfileEndpoint.body(request, SelfProfileModels.SettingsInput.class)
                .flatMap(input -> settings.update(account, input))))
            .POST("/self-profile-settings/retry-audit", request -> write(request, settings::retryAudit))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class, SelfProfileEndpoint::error)).build();
    }
    private <T> Mono<ServerResponse> write(ServerRequest request, Function<Account, Mono<T>> action) {
        return accounts.current().flatMap(account -> guard.check(request).then(Mono.defer(() -> action.apply(account)))).flatMap(SelfProfileEndpoint::json);
    }
}
