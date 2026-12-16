package com.bi1kbu.qsl.teammail;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.bi1kbu.qsl.security.SelfProfileAccounts;
import com.bi1kbu.qsl.security.SelfProfileAccounts.Account;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class TeamMailEndpointTest {
    private final SelfProfileAccounts accounts = mock(SelfProfileAccounts.class);
    private final TeamMailService service = mock(TeamMailService.class);
    private final Account account = new Account("alice", Instant.parse("2026-12-07T12:00:00Z"));
    private final WebTestClient http = WebTestClient.bindToRouterFunction(new TeamMailEndpoint(accounts, service).endpoint()).build();
    @BeforeEach void authenticate() { when(accounts.current()).thenReturn(Mono.just(account)); }

    @ParameterizedTest
    @CsvSource({"GET,team-mail/capabilities", "GET,team-mail/recipients", "POST,team-mail/preview", "GET,team-mail-templates",
        "POST,team-mail-templates", "PUT,team-mail-templates/template", "POST,team-mail-templates/template/retry-audit",
        "GET,team-mail-messages", "POST,team-mail-messages", "GET,team-mail-messages/message",
        "POST,team-mail-messages/message/retry-audit", "GET,team-mail-requests/request"})
    void authenticationPrecedesBodyParsingAndBusiness(String method, String route) {
        when(accounts.current()).thenReturn(Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录")));
        http.method(HttpMethod.valueOf(method)).uri("/" + route).contentType(MediaType.APPLICATION_JSON).bodyValue("{")
            .exchange().expectStatus().isUnauthorized().expectHeader().valueEquals("Cache-Control", "no-store");
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "", "null", "{\"version\":1.5}", "{\"version\":\"1\"}", "{\"version\":true}"})
    void malformedAndCoercedVersionsCannotReachBusiness(String input) {
        http.put().uri("/team-mail-templates/template").contentType(MediaType.APPLICATION_JSON).bodyValue(input)
            .exchange().expectStatus().isBadRequest();
        verifyNoInteractions(service);
    }

    @Test void thereIsNoSendAgainEndpoint() {
        http.post().uri("/team-mail-messages/message/send").exchange().expectStatus().isNotFound();
        http.post().uri("/team-mail-messages/message/retry").exchange().expectStatus().isNotFound();
        verifyNoInteractions(service);
    }
}
