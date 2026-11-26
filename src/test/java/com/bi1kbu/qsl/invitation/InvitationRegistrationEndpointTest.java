package com.bi1kbu.qsl.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.SelfProfileWriteGuard;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.DefaultCsrfToken;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

class InvitationRegistrationEndpointTest {
    private final InvitationService invitations = mock(InvitationService.class);
    private final InvitationRegistrationService registrations = mock(InvitationRegistrationService.class);
    private final InvitationRegistrationOptions options = mock(InvitationRegistrationOptions.class);
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        var endpoint = new InvitationRegistrationEndpoint(new SelfProfileWriteGuard(), invitations, registrations, options);
        http = WebTestClient.bindToRouterFunction(endpoint.endpoint()).webFilter((exchange, chain) -> {
            if (exchange.getRequest().getHeaders().getFirst("Test-Native-Csrf") != null) {
                exchange.getAttributes().put(CsrfToken.class.getName(), Mono.just(new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "native-session-token")));
            }
            return chain.filter(exchange);
        }).configureClient().baseUrl("http://localhost").build();
        when(invitations.inspect(anyString())).thenReturn(Mono.just(new InvitationModels.Validity(
            Instant.parse("2026-11-24T12:30:00Z"), Instant.parse("2026-12-01T12:30:00Z"))));
        when(options.get()).thenReturn(Mono.just(new InvitationRegistrationOptions.Options(true, true,
            List.of(new InvitationRegistrationOptions.Agreement("站点协议", "/agreement")),
            new InvitationRegistrationOptions.Limits(4, 63, 5, 257))));
    }

    @Test
    void staticPageDoesNotReflectQueryInputsAndHasPrivateHeaders() {
        http.get().uri("/registration-invitation/page?token=PRIVATE_TOKEN&username=PRIVATE_NAME").exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value).contains("frame-ancestors 'none'", "form-action 'none'").doesNotContain("unsafe-inline"))
            .expectBody(String.class).value(body -> assertThat(body).contains("invitation-registration.js", "noindex,nofollow", "confirmPassword")
                .doesNotContain("PRIVATE_TOKEN", "PRIVATE_NAME", "<script>", "<style>"));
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
    void nativeVerificationAndNormalSignupAreNotReimplementedByThisRouter() {
        for (String path : List.of("/signup", "/signup/send-email-code", "/registration-invitation/send-email-code")) {
            http.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isNotFound();
        }
    }

    private Session session() {
        var result = http.get().uri("/registration-invitation/session").exchange().expectStatus().isOk()
            .expectBody(SelfProfileWriteGuard.Token.class).returnResult();
        return new Session(result.getResponseCookies().getFirst("SESSION").getValue(), result.getResponseBody().token());
    }
    private record Session(String cookie, String token) { }
}
