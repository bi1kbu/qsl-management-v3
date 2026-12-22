package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.yaml.snakeyaml.Yaml;

class ApplicationRequestPageEndpointTest {
    private WebTestClient http;

    @BeforeEach
    void setup() throws IOException {
        http = WebTestClient.bindToRouterFunction(new ApplicationRequestPageEndpoint().endpoint()).build();
    }

    @Test
    void postalSuggestionsAreMappedToBundledAssets() throws IOException {
        var loader = getClass().getClassLoader();
        try (var reader = new InputStreamReader(loader.getResourceAsStream(
            "extensions/qsl-application-assets.yaml"), StandardCharsets.UTF_8)) {
            Map<String, Object> proxy = new Yaml().load(reader);
            assertThat(proxy.get("kind")).isEqualTo("ReverseProxy");
            var rules = (List<?>) proxy.get("rules");
            for (var path : List.of("application-postal.js", "postal-suggestions.js", "postal-suggestions.css",
                "postal/countries.json", "postal/regions.json")) {
                var rule = rules.stream().map(item -> (Map<?, ?>) item)
                    .filter(item -> ("/" + path).equals(item.get("path"))).findFirst().orElseThrow();
                var file = (Map<?, ?>) rule.get("file");
                String resource = file.get("directory") + "/" + file.get("filename");
                assertThat(resource).isEqualTo("static/" + path);
                assertThat(loader.getResource(resource)).isNotNull();
            }
        }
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
                    "application-confirm.js", "application-confirm.css",
                    "application-postal.js", "postal-suggestions.css")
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
