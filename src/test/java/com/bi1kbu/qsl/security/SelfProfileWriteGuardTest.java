package com.bi1kbu.qsl.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

class SelfProfileWriteGuardTest {
    private WebTestClient client;
    private final AtomicInteger writes = new AtomicInteger();

    @BeforeEach
    void setup() {
        var guard = new SelfProfileWriteGuard();
        client = WebTestClient.bindToRouterFunction(RouterFunctions.route()
            .GET("/session", guard::session)
            .POST("/write", request -> guard.check(request).then(Mono.defer(() -> ServerResponse.ok()
                .bodyValue(Map.of("saved", writes.incrementAndGet())))))
            .build()).configureClient().baseUrl("http://localhost").build();
    }

    @Test
    void sessionTokenPermitsSameOriginJsonWriteAndIsStableWithinSession() {
        var session = session();
        client.get().uri("/session").cookie("SESSION", session.cookie()).exchange()
            .expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody(SelfProfileWriteGuard.Token.class)
            .value(body -> assertThat(body.token()).isEqualTo(session.token()));
        client.post().uri("/write").cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).header("Origin", "http://localhost")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isOk();
        assertThat(writes).hasValue(1);
    }

    @Test
    void tokenFromAnotherSessionOrAbsentTokenCannotAuthorizeWrite() {
        var one = session();
        var two = session();
        client.post().uri("/write").cookie("SESSION", two.cookie())
            .header(SelfProfileWriteGuard.HEADER, one.token()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("{}").exchange().expectStatus().isForbidden();
        client.post().uri("/write").cookie("SESSION", one.cookie())
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isForbidden();
        assertThat(writes).hasValue(0);
    }

    @Test
    void crossOriginAndOpaqueOriginsAreRejectedEvenWithCorrectToken() {
        var session = session();
        for (String origin : new String[] {"https://other.example", "null", "//localhost", "http://localhost:8080", "http://localhost/path"}) {
            client.post().uri("/write").cookie("SESSION", session.cookie())
                .header(SelfProfileWriteGuard.HEADER, session.token()).header("Origin", origin)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
                .exchange().expectStatus().isForbidden();
        }
        client.post().uri("/write").cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).header("Sec-Fetch-Site", "cross-site")
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchange().expectStatus().isForbidden();
        assertThat(writes).hasValue(0);
    }

    @Test
    void simpleFormSubmissionsAreRejected() {
        var session = session();
        client.post().uri("/write").cookie("SESSION", session.cookie())
            .header(SelfProfileWriteGuard.HEADER, session.token()).contentType(MediaType.TEXT_PLAIN)
            .bodyValue("{}").exchange().expectStatus().isEqualTo(415);
        assertThat(writes).hasValue(0);
    }

    private Session session() {
        var response = client.get().uri("/session").exchange().expectStatus().isOk()
            .expectBody(SelfProfileWriteGuard.Token.class).returnResult();
        var cookie = response.getResponseCookies().getFirst("SESSION");
        assertThat(cookie).isNotNull();
        assertThat(response.getResponseBody()).isNotNull();
        return new Session(cookie.getValue(), response.getResponseBody().token());
    }

    private record Session(String cookie, String token) { }
}
