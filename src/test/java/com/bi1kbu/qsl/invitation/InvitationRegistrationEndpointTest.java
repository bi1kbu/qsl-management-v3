package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.DefaultCsrfToken;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class InvitationRegistrationEndpointTest {
    private final InvitationService invitations = mock(InvitationService.class);
    private final InvitationRegistrationService registrations = mock(InvitationRegistrationService.class);
    private final InvitationRegistrationOptions options = mock(InvitationRegistrationOptions.class);
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        var endpoint = new InvitationRegistrationEndpoint(new SelfProfileWriteGuard(), invitations, registrations, options,
            new ApplicationPublicRateLimits(RateLimiterRegistry.ofDefaults()));
        http = WebTestClient.bindToRouterFunction(endpoint.endpoint()).webFilter((exchange, chain) -> {
            if (exchange.getRequest().getHeaders().getFirst("Test-Native-Csrf") != null) {
                exchange.getAttributes().put(CsrfToken.class.getName(), Mono.just(new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "native-session-token")));
            }
            return chain.filter(exchange.mutate().request(exchange.getRequest().mutate()
                .remoteAddress(new InetSocketAddress("192.0.2.10", 42000)).build()).build());
        }).configureClient().baseUrl("http://localhost").build();
        when(invitations.inspect(anyString())).thenReturn(Mono.just(new InvitationModels.Validity(
            Instant.parse("2026-11-24T12:30:00Z"), Instant.parse("2026-12-01T12:30:00Z"))));
        when(options.registrationAllowed()).thenReturn(Mono.just(true));
        when(options.get()).thenReturn(Mono.just(new InvitationRegistrationOptions.Options(true, true,
            List.of(new InvitationRegistrationOptions.Agreement("站点协议", "/agreement")),
            new InvitationRegistrationOptions.Limits(4, 63, 5, 257))));
    }

    @Test
    void pageDoesNotReflectQueryInputsAndHasPrivateHeaders() {
        http.get().uri("/registration-invitation/page?token=PRIVATE_TOKEN&username=PRIVATE_NAME").exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value).contains("frame-ancestors 'none'", "form-action 'none'").doesNotContain("unsafe-inline"))
            .expectBody(String.class).value(body -> assertThat(body).contains("invitation-registration.js", "noindex,nofollow", "confirmPassword",
                    "data-allow-registration=\"true\"")
                .doesNotContain("PRIVATE_TOKEN", "PRIVATE_NAME", "<script>", "<style>"));
    }

    @Test
    void pageReadsAvailabilityWithoutAnInvitationOrSession() {
        when(options.registrationAllowed()).thenReturn(Mono.just(false), Mono.just(true));
        for (boolean allowed : List.of(false, true)) {
            http.get().uri("/registration-invitation/page").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody(String.class).value(body -> assertThat(body)
                    .contains("data-allow-registration=\"" + allowed + "\""));
        }
        verify(invitations, never()).inspect(anyString());
    }

    @Test
    void signupAndStatusRequireOwnSessionCsrfBeforeParsingOrCallingServices() {
        for (String route : List.of("signup", "status", "context")) {
            http.post().uri("/registration-invitation/" + route).contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().expectStatus().isForbidden().expectHeader().valueEquals("Cache-Control", "no-store");
        }
        verify(registrations, never()).register(any()); verify(registrations, never()).check(any());
        verify(invitations, never()).inspect(anyString());
    }

    @Test
    void contextSuppliesValidityTimestampsAndNativeCsrf() {
        var session = session();
        http.post().uri("/registration-invitation/context").cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).header("Test-Native-Csrf", "true")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"token\":\"opaque\"}").exchange().expectStatus().isOk()
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("$.createdAt").isEqualTo("2026-11-24T12:30:00Z")
            .jsonPath("$.expiresAt").isEqualTo("2026-12-01T12:30:00Z")
            .jsonPath("$.nativeCsrf.headerName").isEqualTo("X-CSRF-TOKEN")
            .jsonPath("$.nativeCsrf.token").isEqualTo("native-session-token")
            .jsonPath("$.registration.mustVerifyEmailOnRegistration").isEqualTo(true);
    }

    @Test
    void missingNativeCsrfWhenEmailVerificationIsRequiredFailsInsteadOfBypassingIt() {
        var session = session();
        http.post().uri("/registration-invitation/context").cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"token\":\"opaque\"}").exchange().expectStatus().isEqualTo(503)
            .expectBody().jsonPath("$.message").value(value -> assertThat(value.toString()).contains("安全校验"));
        verify(registrations, never()).register(any());
    }

    @Test
    void closedContextCanBeShownWithoutNativeEmailCsrf() {
        when(options.get()).thenReturn(Mono.just(new InvitationRegistrationOptions.Options(false, true,
            List.of(), new InvitationRegistrationOptions.Limits(4, 63, 5, 257))));
        var session = session();
        http.post().uri("/registration-invitation/context").cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{\"token\":\"opaque\"}").exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.registration.allowRegistration").isEqualTo(false);
    }

    @Test
    void nativeVerificationAndNormalSignupAreNotReimplementedByThisRouter() {
        for (String path : List.of("/signup", "/signup/send-email-code", "/registration-invitation/send-email-code")) {
            http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isNotFound();
        }
    }

    @Test
    void shortCodeAttemptsShareTheSameSourceBudgetAcrossEndpointsAndBrowserSessions() {
        var rejected = Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "邀请码无效"));
        when(registrations.register(any())).thenReturn(rejected.cast(InvitationModels.Result.class));
        when(registrations.check(any())).thenReturn(rejected.cast(InvitationModels.Result.class));
        when(invitations.inspect("AB1234CD")).thenReturn(rejected.cast(InvitationModels.Validity.class));
        var session = session();
        var routes = List.of("context", "signup", "status");
        for (int attempt = 0; attempt < 20; attempt++) {
            postCode(routes.get(attempt % routes.size()), session, "AB1234CD").expectStatus().isNotFound();
        }
        var next = session();
        for (String route : routes) {
            postCode(route, next, "AB1234CD").expectStatus().isEqualTo(429);
        }
        postCode("context", next, "A".repeat(43)).expectStatus().isOk();
    }

    private WebTestClient.ResponseSpec postCode(String route, Session session, String code) {
        return http.post().uri("/registration-invitation/" + route).cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).header("Test-Native-Csrf", "true")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"token\":\"" + code + "\"}").exchange();
    }

    private Session session() {
        var result = http.get().uri("/registration-invitation/session").exchange().expectStatus().isOk()
            .expectBody(SelfProfileWriteGuard.Token.class).returnResult();
        return new Session(result.getResponseCookies().getFirst("SESSION").getValue(), result.getResponseBody().token());
    }
    private record Session(String cookie, String token) { }
}
