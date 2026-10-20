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

/** Direct storage access must not bypass business invariants or complete-content auditing. */
@Component
public class StorageWriteGuard implements AdditionalWebFilter {
    private static final Set<HttpMethod> READ_METHODS = Set.of(
        HttpMethod.GET, HttpMethod.HEAD, HttpMethod.OPTIONS);
    private static final byte[] REJECTION = ("{\"status\":403,\"message\":"
        + "\"请通过 QSL 业务接口操作；禁止直接写入或绕过完整卡片内容审计\"}")
        .getBytes(StandardCharsets.UTF_8);
    private final ServerWebExchangeMatcher privateContent = ServerWebExchangeMatchers.pathMatchers(
        "/apis/qsl.halo.run/*/cards", "/apis/qsl.halo.run/*/cards/**",
        "/apis/qsl.halo.run/*/parcels", "/apis/qsl.halo.run/*/parcels/**");
    private final ServerWebExchangeMatcher storage =
        ServerWebExchangeMatchers.pathMatchers("/apis/qsl.halo.run/**");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var method = exchange.getRequest().getMethod();
        if (HttpMethod.OPTIONS.equals(method)) {
            return chain.filter(exchange);
        }
        var matcher = READ_METHODS.contains(method) ? privateContent : storage;
        return matcher.matches(exchange).flatMap(match -> {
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
