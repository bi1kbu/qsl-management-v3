package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

class ApplicationRequestShortPathFilterTest {
    private final ApplicationRequestShortPathFilter filter = new ApplicationRequestShortPathFilter();

    @ParameterizedTest
    @CsvSource({"/online_eyeball,online", "/online_eyeball/,online", "/oe,online", "/oe/,online",
        "/qsl_card,qsl", "/qsl_card/,qsl"})
    void confirmedAliasesKeepInstanceAndEmbedParameters(String path, String page) {
        var result = apply(HttpMethod.GET, path + "?callsignId=scope-a&cs=BG1ABC&embed=1&eid=frame-a");
        assertThat(result.getRequest().getPath().value())
            .isEqualTo("/apis/api.qsl.halo.run/v1alpha1/public-applications/" + page);
        assertThat(result.getRequest().getURI().getRawQuery())
            .isEqualTo("callsignId=scope-a&cs=BG1ABC&embed=1&eid=frame-a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/eyeball", "/eyeball/card-id", "/eb", "/online_eyeball/card-id", "/qsl_card/extra", "/oe//"})
    void unrelatedAndOldCardPathsRemainUntouched(String path) {
        assertThat(apply(HttpMethod.GET, path).getRequest().getPath().value()).isEqualTo(path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/online_eyeball", "/oe", "/qsl_card"})
    void mutationsAreNeverRewritten(String path) {
        assertThat(apply(HttpMethod.POST, path).getRequest().getPath().value()).isEqualTo(path);
    }

    private ServerWebExchange apply(HttpMethod method, String path) {
        var captured = new AtomicReference<ServerWebExchange>();
        // The String overload collapses repeated slashes before the filter can inspect them.
        var uri = URI.create(path);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(method, uri).build());
        assertThat(exchange.getRequest().getPath().value()).isEqualTo(uri.getRawPath());
        filter.filter(exchange, value -> { captured.set(value); return Mono.empty(); }).block();
        return captured.get();
    }
}
