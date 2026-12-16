package com.bi1kbu.qsl.security;

import com.bi1kbu.qsl.QslStorage;
import java.nio.charset.StandardCharsets;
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

/** Private business data and audit rules require controlled business endpoints. */
@Component
public class StorageWriteGuard implements AdditionalWebFilter {
    private static final byte[] REJECTION = ("{\"status\":403,\"message\":"
        + "\"请通过 QSL 业务接口操作；禁止直接读取或写入业务存储\"}")
        .getBytes(StandardCharsets.UTF_8);
    private final ServerWebExchangeMatcher storage =
        ServerWebExchangeMatchers.pathMatchers(
            "/apis/" + QslStorage.GROUP + "/**", "/apis/qsl-management.bi1kbu.com/**");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var method = exchange.getRequest().getMethod();
        if (HttpMethod.OPTIONS.equals(method)) {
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
