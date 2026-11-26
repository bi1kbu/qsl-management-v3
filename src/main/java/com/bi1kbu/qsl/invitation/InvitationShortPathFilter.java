package com.bi1kbu.qsl.invitation;

import org.springframework.http.HttpMethod;
import org.springframework.lang.NonNull;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.security.AdditionalWebFilter;

@Component
public class InvitationShortPathFilter implements AdditionalWebFilter {
    @Override public Mono<Void> filter(@NonNull ServerWebExchange exchange, @NonNull WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (exchange.getRequest().getMethod() != HttpMethod.GET || !("/qsl/invite".equals(path) || "/qsl/invite/".equals(path))) {
            return chain.filter(exchange);
        }
        return chain.filter(exchange.mutate().request(exchange.getRequest().mutate()
            .path("/apis/api.qsl.halo.run/v1alpha1/registration-invitation/page").build()).build());
    }
    @Override public int getOrder() { return SecurityWebFiltersOrder.AUTHORIZATION.getOrder() - 1; }
}
