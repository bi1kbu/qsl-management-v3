package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

class ApplicationPublicPageEndpointTest {
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        http = WebTestClient.bindToRouterFunction(new ApplicationPublicPageEndpoint().endpoint()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/application-progress", "/application-correction"})
    void staticPagesNeverReflectCredentialsAndUseReceiptPrivacyHeaders(String path) {
        http.get().uri(path + "?token=PRIVATE_TOKEN&applicationId=PRIVATE_ID")
            .exchange().expectStatus().isOk().expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
            .expectHeader().valueEquals("Cache-Control", "no-store")
            .expectHeader().valueEquals("Referrer-Policy", "no-referrer")
            .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
            .expectHeader().value("Content-Security-Policy", value -> assertThat(value)
                .contains("default-src 'none'", "script-src 'self'", "style-src 'self'", "connect-src 'self'",
                    "frame-ancestors 'none'", "base-uri 'none'", "form-action 'none'")
                .doesNotContain("unsafe-inline", "unsafe-eval"))
            .expectBody(String.class).value(body -> assertThat(body)
                .contains("application-public.js", "application-public.css", "noindex,nofollow")
                .doesNotContain("PRIVATE_TOKEN", "PRIVATE_ID", "<script>", "<style>"));
    }

    @Test
    void progressPageContainsNoCorrectionFormOrReceiptAction() {
        http.get().uri("/application-progress").exchange().expectStatus().isOk()
            .expectBody(String.class).value(body -> assertThat(body)
                .contains("data-page=\"progress\"", "申请进度")
                .doesNotContain("application-confirm.js", "application-confirm.css")
                .doesNotContain("<form", "id=\"email\"", "id=\"address-line1\"", "id=\"address-line2\"", "id=\"submit\"", "确认收件"));
    }

    @Test
    void correctionPageKeepsNotificationEmailReadOnlyAndRequiresAllFourBureauFacts() {
        http.get().uri("/application-correction").exchange().expectStatus().isOk()
            .expectBody(String.class).value(body -> {
                assertThat(body).contains("<span id=\"email\"></span>", "id=\"proposal-email\"", "UTC",
                    "application-confirm.js", "application-confirm.css");
                for (String id : new String[] {"name", "country", "recipient", "address-line2"}) {
                    assertThat(body).containsPattern("id=\"proposal-" + id + "\"[^>]*required");
                }
                assertThat(body).doesNotContain("<input id=\"email\"", "id=\"token\"");
            });
    }

    @ParameterizedTest
    @ValueSource(strings = {"/application-progress/view", "/application-correction/view",
        "/application-correction/submit", "/eyeball", "/qsl_card", "/application-progress/extra"})
    void pagesDoNotAddOtherGetRoutes(String path) {
        http.get().uri(path).exchange().expectStatus().isNotFound();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/application-progress", "/application-correction"})
    void pageEndpointsNeverHandleMutations(String path) {
        http.post().uri(path).exchange().expectStatus().isNotFound();
    }
}
