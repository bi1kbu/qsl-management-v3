package com.bi1kbu.qsl.api;

import com.bi1kbu.qsl.application.ApplicationPublicRateLimits;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import run.halo.app.security.AdditionalWebFilter;

/** Public capability routes share budgets; authenticated Console actions keep their own permissions. */
@Component
public class ApplicationPublicRateLimitFilter implements AdditionalWebFilter {
    private static final String BASE = "/apis/api.qsl.halo.run/v1alpha1/";
    private static final List<PathPattern> READS = patterns("public-applications/entry", "public-applications/qsos",
        "public-applications/online-callsign",
        "public-applications/designs", "public-applications/bureaus", "public-applications/email/verify",
        "application-progress/view", "application-correction/view", "application-correction/bureaus",
        "receipt/entry", "receipt/lookup");
    private static final List<PathPattern> WRITES = patterns("public-applications/submit", "application-correction/submit",
        "receipt/confirm-by-number");
    private final ApplicationPublicRateLimits limits;

    public ApplicationPublicRateLimitFilter(ApplicationPublicRateLimits limits) { this.limits = limits; }

    @Override
    public Mono<Void> filter(@NonNull ServerWebExchange exchange, @NonNull WebFilterChain chain) {
        if (exchange.getRequest().getMethod() != HttpMethod.POST) { return chain.filter(exchange); }
        var path = exchange.getRequest().getPath().pathWithinApplication();
        // Use the same decoded-segment and matrix-parameter matching as RouterFunctions.
        boolean write = WRITES.stream().anyMatch(pattern -> pattern.matches(path));
        if (!write && READS.stream().noneMatch(pattern -> pattern.matches(path))) { return chain.filter(exchange); }
        return Mono.defer(() -> {
            try {
                String source = PublicRequestSource.of(exchange.getRequest());
                if (write) { limits.requireWrite(source); } else { limits.requireQuery(source); }
            } catch (ResponseStatusException error) {
                var response = exchange.getResponse();
                response.setStatusCode(error.getStatusCode());
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                response.getHeaders().setCacheControl("no-store");
                response.getHeaders().set("Referrer-Policy", "no-referrer");
                response.getHeaders().set("X-Content-Type-Options", "nosniff");
                int status = error.getStatusCode().value();
                if (status == 429) { response.getHeaders().set("Retry-After", "60"); }
                String message = status == 429 ? "请求过于频繁，请稍后再试" : "公开申请访问繁忙，请稍后再试";
                byte[] body = ("{\"status\":" + status + ",\"message\":\"" + message + "\"}").getBytes(StandardCharsets.UTF_8);
                return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
            }
            return chain.filter(exchange);
        });
    }

    private static List<PathPattern> patterns(String... routes) {
        return Arrays.stream(routes).map(route -> PathPatternParser.defaultInstance.parse(BASE + route)).toList();
    }

    @Override
    public int getOrder() { return SecurityWebFiltersOrder.AUTHORIZATION.getOrder() - 1; }
}
