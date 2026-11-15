package com.bi1kbu.qsl.api;

import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.lang.NonNull;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.security.AdditionalWebFilter;

/** Only the confirmed online application aliases; /eyeball remains outside this feature. */
@Component
public class ApplicationRequestShortPathFilter implements AdditionalWebFilter {
    private static final String BASE = "/apis/api.qsl.halo.run/v1alpha1/public-applications/";
    private static final Map<String, String> PATHS = Map.of(
        "/online_eyeball", BASE + "online", "/oe", BASE + "online", "/qsl_card", BASE + "qsl");

    @Override
    public Mono<Void> filter(@NonNull ServerWebExchange exchange, @NonNull WebFilterChain chain) {
        if (exchange.getRequest().getMethod() != HttpMethod.GET) { return chain.filter(exchange); }
        String source = exchange.getRequest().getPath().pathWithinApplication().value();
        String target = PATHS.get(source.endsWith("/") ? source.substring(0, source.length() - 1) : source);
        if (target == null) { return chain.filter(exchange); }
        return chain.filter(exchange.mutate().request(exchange.getRequest().mutate().path(target).build()).build());
    }

    @Override
    public int getOrder() { return SecurityWebFiltersOrder.AUTHORIZATION.getOrder() - 1; }
}
