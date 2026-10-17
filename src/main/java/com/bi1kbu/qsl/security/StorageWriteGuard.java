package com.bi1kbu.qsl.security;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.security.AdditionalWebFilter;

/** Business invariants apply to administrators too; direct Extension writes bypass them. */
@Component
public class StorageWriteGuard implements AdditionalWebFilter {
    private static final Set<HttpMethod> READ_METHODS = Set.of(
        HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS);
    private static final byte[] REJECTION = ("{\"status\":403,\"message\":"
        + "\"请通过 QSL 业务接口写入；禁止直接修改 Extension 存储\"}")
        .getBytes(StandardCharsets.UTF_8);
    private final ServerWebExchangeMatcher storage =
        ServerWebExchangeMatchers.pathMatchers("/apis/qsl.halo.run/**");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (READ_METHODS.contains(exchange.getRequest().getMethod())) {
            return chain.filter(exchange);
        }
        return storage.matches(exchange).flatMap(match -> {
            if (!match.isMatch()) {
                return chain.filter(exchange);
            }
            var response = exchange.getResponse();
            response.setStatusCode(HttpStatus.FORBIDDEN);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(REJECTION)));
        });
    }
}
