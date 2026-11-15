package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

class ApplicationRequestPageEndpointTest {
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        http = WebTestClient.bindToRouterFunction(new ApplicationRequestPageEndpoint().endpoint()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"online", "qsl"})
    void pagesUseTheirOwnEstablishedStylesAndDoNotReflectQueryInputs(String kind) {
        http.get().uri("/public-applications/" + kind + "?cs=PRIVATE_VALUE&callsignId=PRIVATE_SCOPE")
            .exchange().expectStatus().isOk().expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value)
                .contains("script-src 'self'", "style-src 'self'", "connect-src 'self'", "form-action 'none'")
                .doesNotContain("frame-ancestors", "unsafe-inline", "unsafe-eval"))
            .expectBody(String.class).value(body -> assertThat(body)
                .contains("application-" + kind + ".css", "application-request.js",
                    "application-confirm.js", "application-confirm.css")
                .containsPattern("id=\"email\"[^>]*required[^>]*type=\"email\"")
                .contains("id=\"verification\"", "id=\"email-code\"", "[0-9]{6}")
                .doesNotContain("PRIVATE_VALUE", "PRIVATE_SCOPE", "receipt.css", "<script>", "<style>"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/eyeball", "/public-applications/submit", "/public-applications/online/card-id",
        "/public-applications/qsl/extra"})
    void pageRouterDoesNotAddUnrelatedPaths(String path) {
        http.get().uri(path).exchange().expectStatus().isNotFound();
    }
}
