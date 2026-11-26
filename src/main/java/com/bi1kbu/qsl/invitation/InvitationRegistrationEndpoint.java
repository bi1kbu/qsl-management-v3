package com.bi1kbu.qsl.invitation;

import com.bi1kbu.qsl.api.PublicRequestSource;
import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.csrf.CsrfToken;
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
public class InvitationRegistrationEndpoint implements CustomEndpoint {
    private final SelfProfileWriteGuard guard;
    private final InvitationService invitations;
    private final InvitationRegistrationService registrations;
    private final InvitationRegistrationOptions options;
    private final ApplicationPublicRateLimits limits;
    private final String page;
    public InvitationRegistrationEndpoint(SelfProfileWriteGuard guard, InvitationService invitations,
                                          InvitationRegistrationService registrations, InvitationRegistrationOptions options,
                                          ApplicationPublicRateLimits limits) throws IOException {
        this.guard = guard; this.invitations = invitations; this.registrations = registrations; this.options = options;
        this.limits = limits;
        page = new ClassPathResource("invitation-registration.html", getClass().getClassLoader()).getContentAsString(StandardCharsets.UTF_8);
    }
    record Token(String token) { }
    record NativeCsrf(String headerName, String token) { }
    record Context(Instant createdAt, Instant expiresAt, InvitationRegistrationOptions.Options registration, NativeCsrf nativeCsrf) { }
    @Override public GroupVersion groupVersion() { return new GroupVersion("api.qsl.halo.run", "v1alpha1"); }
    @Override public RouterFunction<ServerResponse> endpoint() {
        String path = "/registration-invitation";
        return RouterFunctions.route()
            .GET(path + "/page", request -> options.registrationAllowed().flatMap(allowed -> ServerResponse.ok().contentType(MediaType.TEXT_HTML)
                .header("Cache-Control", "no-store").header("Referrer-Policy", "no-referrer")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; "
                    + "img-src 'self'; font-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
                .bodyValue(page.replace("{{allowRegistration}}", allowed.toString()))))
            .GET(path + "/session", guard::session)
            .POST(path + "/context", request -> guard.check(request).then(InvitationEndpoint.body(request, Token.class))
                .doOnNext(input -> checkShortCodeLimit(request, input.token()))
                .flatMap(input -> invitations.inspect(input.token())).flatMap(validity -> options.get()
                    .flatMap(settings -> nativeCsrf(request, settings.allowRegistration() && settings.mustVerifyEmailOnRegistration())
                        .map(csrf -> new Context(validity.createdAt(), validity.expiresAt(), settings, csrf))))
                .flatMap(InvitationEndpoint::json))
            .POST(path + "/signup", request -> guard.check(request).then(InvitationEndpoint.body(request, InvitationModels.Register.class))
                .doOnNext(input -> checkShortCodeLimit(request, input.token()))
                .flatMap(registrations::register).flatMap(InvitationEndpoint::json))
            .POST(path + "/status", request -> guard.check(request).then(InvitationEndpoint.body(request, InvitationModels.Check.class))
                .doOnNext(input -> checkShortCodeLimit(request, input.token()))
                .flatMap(registrations::check).flatMap(InvitationEndpoint::json))
            .filter((request, next) -> Mono.defer(() -> next.handle(request)).onErrorResume(ResponseStatusException.class, InvitationEndpoint::error))
            .build();
    }
    private void checkShortCodeLimit(ServerRequest request, String token) {
        if (InvitationTokens.isShortAttempt(token)) { limits.requireInvitationCode(PublicRequestSource.of(request)); }
    }
    private static Mono<NativeCsrf> nativeCsrf(ServerRequest request, boolean required) {
        Mono<CsrfToken> nativeToken = request.exchange().getAttribute(CsrfToken.class.getName());
        if (nativeToken == null) {
            return required ? Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Halo 注册验证码安全校验尚未就绪，请刷新页面或联系管理员")) : Mono.just(new NativeCsrf(null, null));
        }
        return nativeToken.map(value -> new NativeCsrf(value.getHeaderName(), value.getToken()));
    }
}
