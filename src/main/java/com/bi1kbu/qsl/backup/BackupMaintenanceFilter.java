package com.bi1kbu.qsl.backup;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.security.AdditionalWebFilter;

/** Keeps the complete controlled HTTP action, including its final audit writes, inside one lease. */
@Component
public class BackupMaintenanceFilter implements AdditionalWebFilter {
    private static final byte[] UNAVAILABLE = ("{\"status\":503,\"message\":"
        + "\"QSL 正在维护，请稍后重试\"}").getBytes(StandardCharsets.UTF_8);
    private final ServerWebExchangeMatcher business = ServerWebExchangeMatchers.pathMatchers(
        "/apis/console.api.qsl.halo.run/**", "/apis/api.qsl.halo.run/**");
    private final ServerWebExchangeMatcher controls = ServerWebExchangeMatchers.pathMatchers(
        "/apis/console.api.qsl.halo.run/v1alpha1/backups",
        "/apis/console.api.qsl.halo.run/v1alpha1/backups/**",
        "/apis/console.api.qsl.halo.run/v1alpha1/v2-migration",
        "/apis/console.api.qsl.halo.run/v1alpha1/v2-migration/**");
    private final QslMaintenance maintenance;

    public BackupMaintenanceFilter(QslMaintenance maintenance) {
        this.maintenance = maintenance;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return business.matches(exchange).flatMap(match -> {
            if (!match.isMatch()) return chain.filter(exchange);
            return controls.matches(exchange).flatMap(control -> control.isMatch() ? chain.filter(exchange)
                : withLease(maintenance, exchange, () -> chain.filter(exchange)));
        });
    }

    /** Also used by the native import-original mutation boundary; unrelated Halo requests stay outside. */
    public static Mono<Void> withLease(QslMaintenance maintenance, ServerWebExchange exchange,
                                        Supplier<Mono<Void>> operation) {
        return Mono.defer(() -> {
            var admitted = new AtomicBoolean();
            return maintenance.run(() -> {
                admitted.set(true);
                return operation.get();
            }).onErrorResume(ResponseStatusException.class, error -> {
                if (admitted.get() || error.getStatusCode().value() != 503) return Mono.error(error);
                var response = exchange.getResponse();
                response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                response.getHeaders().setCacheControl("no-store");
                return response.writeWith(Mono.just(response.bufferFactory().wrap(UNAVAILABLE)));
            });
        });
    }
}
