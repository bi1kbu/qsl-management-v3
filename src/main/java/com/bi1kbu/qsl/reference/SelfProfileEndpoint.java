package com.bi1kbu.qsl.reference;

import com.bi1kbu.qsl.api.ApiModels;
import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.IntegerInput;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.annotation.JsonDeserialize;

@Component
public class SelfProfileEndpoint implements CustomEndpoint {
    private final SelfProfileAccounts accounts;
    private final SelfProfileWriteGuard guard;
    private final ProfileClaimService claims;
    private final SelfProfileService profiles;
    private final SelfProfileSettingsService settings;
    public SelfProfileEndpoint(SelfProfileAccounts accounts, SelfProfileWriteGuard guard, ProfileClaimService claims,
                               SelfProfileService profiles, SelfProfileSettingsService settings) {
        this.accounts = accounts; this.guard = guard; this.claims = claims; this.profiles = profiles; this.settings = settings;
    }
    @Override public GroupVersion groupVersion() { return new GroupVersion("uc.api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String claim = "/profile-claims"; String profile = "/profiles/{claimId}";
        return RouterFunctions.route()
            .GET("/self-profile-session", request -> accounts.current().flatMap(account -> guard.session(request)))
            .GET("/self-profile-settings", request -> accounts.current().flatMap(settings::publicSettings).flatMap(SelfProfileEndpoint::json))
            .GET(claim, request -> accounts.current().flatMap(account -> claims.ownList(account, page(request, "page", 1), page(request, "size", 20))).flatMap(SelfProfileEndpoint::json))
            .POST(claim, request -> write(request, account -> body(request, SelfProfileModels.Apply.class).flatMap(input -> claims.apply(account, input))))
            .GET(claim + "/{id}", request -> accounts.current().flatMap(account -> claims.ownGet(account, request.pathVariable("id"))).flatMap(SelfProfileEndpoint::json))
            .POST(claim + "/{id}/retry-audit", request -> write(request, account -> claims.ownRetryAudit(account, request.pathVariable("id"))))
            .GET(profile, request -> accounts.current().flatMap(account -> profiles.get(account, request.pathVariable("claimId"))).flatMap(SelfProfileEndpoint::json))
            .PUT(profile + "/email", request -> write(request, account -> body(request, SelfProfileModels.Email.class)
                .flatMap(input -> profiles.email(account, request.pathVariable("claimId"), input))))
            .PUT(profile + "/contact", request -> write(request, account -> body(request, SelfProfileModels.Contact.class)
                .flatMap(input -> profiles.contact(account, request.pathVariable("claimId"), input))))
            .PUT(profile + "/receiving", request -> write(request, account -> body(request, SelfProfileModels.Receiving.class)
                .flatMap(input -> profiles.receiving(account, request.pathVariable("claimId"), input))))
            .GET(profile + "/bureaus", request -> accounts.current().flatMap(account -> profiles.bureauChoices(account,
                request.pathVariable("claimId"), page(request, "page", 1), page(request, "size", 20), request.queryParam("query").orElse(null)))
                .flatMap(SelfProfileEndpoint::json))
            .POST(profile + "/candidates", request -> write(request, account -> body(request, SelfProfileModels.CandidateInput.class)
                .flatMap(input -> profiles.candidate(account, request.pathVariable("claimId"), null, input))))
            .PUT(profile + "/candidates/{id}", request -> write(request, account -> body(request, SelfProfileModels.CandidateInput.class)
                .flatMap(input -> profiles.candidate(account, request.pathVariable("claimId"), request.pathVariable("id"), input))))
            .PUT(profile + "/candidates/{id}/state", request -> write(request, account -> body(request, StateBody.class).map(StateBody::input)
                .flatMap(input -> profiles.candidateState(account, request.pathVariable("claimId"), request.pathVariable("id"), input))))
            .POST(profile + "/addresses", request -> write(request, account -> body(request, SelfProfileModels.AddressInput.class)
                .flatMap(input -> profiles.address(account, request.pathVariable("claimId"), null, input))))
            .PUT(profile + "/addresses/{id}", request -> write(request, account -> body(request, SelfProfileModels.AddressInput.class)
                .flatMap(input -> profiles.address(account, request.pathVariable("claimId"), request.pathVariable("id"), input))))
            .PUT(profile + "/addresses/{id}/state", request -> write(request, account -> body(request, StateBody.class).map(StateBody::input)
                .flatMap(input -> profiles.addressState(account, request.pathVariable("claimId"), request.pathVariable("id"), input))))
            .PUT(profile + "/default-address", request -> write(request, account -> body(request, ReferenceModels.DefaultAddress.class)
                .flatMap(input -> profiles.defaultAddress(account, request.pathVariable("claimId"), input))))
            .POST(profile + "/retry-audit", request -> write(request, account -> profiles.retryAudit(account, request.pathVariable("claimId"))))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class, SelfProfileEndpoint::error)).build();
    }
    private <T> Mono<ServerResponse> write(ServerRequest request, Function<Account, Mono<T>> action) {
        return accounts.current().flatMap(account -> guard.check(request).then(Mono.defer(() -> action.apply(account)))).flatMap(SelfProfileEndpoint::json);
    }
    static int page(ServerRequest request, String name, int fallback) {
        try { return request.queryParam(name).map(Integer::parseInt).orElse(fallback); }
        catch (NumberFormatException error) { throw InputText.invalid("分页参数须为整数"); }
    }
    static <T> Mono<T> body(ServerRequest request, Class<T> type) {
        return request.bodyToMono(type).onErrorMap(ServerWebInputException.class, error -> InputText.invalid("请求内容格式无效，请核对字段类型"))
            .switchIfEmpty(Mono.error(InputText.invalid("请求内容不能为空")));
    }
    static Mono<ServerResponse> json(Object value) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
            .header("X-Content-Type-Options", "nosniff").bodyValue(value);
    }
    static Mono<ServerResponse> error(ResponseStatusException failure) {
        return ServerResponse.status(failure.getStatusCode()).contentType(MediaType.APPLICATION_JSON).header("Cache-Control", "no-store")
            .bodyValue(new ApiModels.Error(failure.getStatusCode().value(), failure.getReason()));
    }
    private record StateBody(@JsonDeserialize(using = IntegerInput.class) Long version, JsonNode deleted) {
        ReferenceModels.State input() {
            if (deleted == null || !deleted.isBoolean()) { throw InputText.invalid("deleted 须明确填写 true 或 false"); }
            return new ReferenceModels.State(version, deleted.booleanValue());
        }
    }
}
