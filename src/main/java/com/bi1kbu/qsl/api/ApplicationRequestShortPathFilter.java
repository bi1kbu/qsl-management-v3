package com.bi1kbu.qsl.api;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.lang.NonNull;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import run.halo.app.security.AdditionalWebFilter;

/** Rewrites public page aliases before Halo authorizes the canonical endpoints. */
@Component
public class ApplicationRequestShortPathFilter implements AdditionalWebFilter {
    private static final String LEGACY_BASE = "/apis/api.qsl-management.bi1kbu.com/v1alpha1/";
    private static final String PUBLIC_BASE = "/apis/api.qsl.halo.run/v1alpha1/";
    private static final String APPLICATIONS = PUBLIC_BASE + "public-applications/";
    private static final String ONLINE_FORM = APPLICATIONS + "online";
    private static final String RECEIPT = PUBLIC_BASE + "receipt";
    private static final String LEGACY_NOTICE = PUBLIC_BASE + "legacy-page";
    private static final String OFFLINE_NOTICE = LEGACY_NOTICE + "/offline";
    private static final String CARD_QUERY = PUBLIC_BASE + "cards/page";
    private static final Pattern LEGACY_CARD_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Map<String, String> PATHS = Map.of(
        "/qsl_card", APPLICATIONS + "qsl",
        "/cards/page", CARD_QUERY,
        LEGACY_BASE + "cards/page", CARD_QUERY);
    private static final Map<String, String> LEGACY_PAGES = Map.of(
        "/online_eyeball", ONLINE_FORM,
        "/oe", ONLINE_FORM,
        LEGACY_BASE + "ONLINE_EYEBALL", ONLINE_FORM,
        "/receipt_public", RECEIPT,
        "/rp", RECEIPT,
        LEGACY_BASE + "receipt-public", RECEIPT,
        "/eyeball", OFFLINE_NOTICE,
        "/EYEBALL", OFFLINE_NOTICE,
        "/eb", OFFLINE_NOTICE,
        LEGACY_BASE + "EYEBALL", OFFLINE_NOTICE);

    @Override
    public Mono<Void> filter(@NonNull ServerWebExchange exchange, @NonNull WebFilterChain chain) {
        var request = exchange.getRequest();
        if (request.getMethod() != HttpMethod.GET) { return chain.filter(exchange); }
        String path = request.getPath().pathWithinApplication().value();
        String source = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        String target = target(source, request);
        if (target == null) { return chain.filter(exchange); }
        return chain.filter(exchange.mutate().request(request.mutate().path(target).build()).build());
    }

    private static String target(String source, ServerHttpRequest request) {
        String target = LEGACY_PAGES.get(source);
        if (target != null) {
            // Only the browser can tell whether a receipt link also carries a 3.0 fragment.
            return !RECEIPT.equals(target) && hasLegacyCardReference(request) ? LEGACY_NOTICE : target;
        }
        int separator = source.lastIndexOf('/');
        if (separator > 0 && LEGACY_PAGES.containsKey(source.substring(0, separator))
            && LEGACY_CARD_ID.matcher(source.substring(separator + 1)).matches()) {
            return LEGACY_NOTICE;
        }
        return PATHS.get(source);
    }

    private static boolean hasLegacyCardReference(ServerHttpRequest request) {
        var query = request.getQueryParams();
        return query.getOrDefault("cardId", List.of()).stream().anyMatch(StringUtils::hasText)
            || query.getOrDefault("cid", List.of()).stream().anyMatch(StringUtils::hasText);
    }

    @Override
    public int getOrder() { return SecurityWebFiltersOrder.AUTHORIZATION.getOrder() - 1; }
}
