package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

class PublicCardPageEndpointTest {
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        http = WebTestClient.bindToRouterFunction(new PublicCardPageEndpoint().endpoint()).build();
    }

    @Test
    void queryPageLoadsItsShellWithSameOriginAssets() {
        http.get().uri("/cards/page?callsignId=PRIVATE_SCOPE").exchange()
            .expectStatus().isOk().expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value)
                .contains("script-src 'self'", "style-src 'self'", "connect-src 'self'", "form-action 'none'"))
            .expectBody(String.class).value(body -> assertThat(body)
                .contains("application-card-query.js", "application-card-query.css")
                .doesNotContain("PRIVATE_SCOPE"));
    }

    @ParameterizedTest
    @CsvSource({"/legacy-page,此旧版卡片链接已停用", "/legacy-page/offline,线下眼球换卡暂未开放"})
    void legacyPagesOnlyShowTheirOwnNotice(String path, String heading) {
        http.get().uri(path + "?cardId=PRIVATE_CARD&cs=PRIVATE_CALL").exchange()
            .expectStatus().isOk().expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectBody(String.class).value(body -> assertThat(body)
                .contains("<h1>" + heading + "</h1>", "application-legacy-page.css", "application-legacy-page.js")
                .doesNotContain("{{heading}}", "{{message}}", "<form", "<button", "PRIVATE_CARD", "PRIVATE_CALL"));
        http.post().uri(path).exchange().expectStatus().isNotFound();
    }
}
