package com.bi1kbu.qsl.security;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Halo excludes /apis from its CSRF matcher; these browser writes use their own session token. */
@Component
public class SelfProfileWriteGuard {
    public static final String HEADER = "X-QSL-Self-CSRF";
    private static final String SESSION_KEY = SelfProfileWriteGuard.class.getName() + ".token";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** The owning endpoint still controls whether this is a signed-in or anonymous session. */
    public Mono<ServerResponse> session(ServerRequest request) {
        return request.session().flatMap(session -> {
            String token;
            synchronized (session.getAttributes()) {
                token = session.getAttribute(SESSION_KEY);
                if (token == null) {
                    byte[] bytes = new byte[32];
                    RANDOM.nextBytes(bytes);
                    token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                    session.getAttributes().put(SESSION_KEY, token);
                }
            }
            return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .bodyValue(new Token(token));
        });
    }

    public Mono<Void> check(ServerRequest request) {
        return Mono.defer(() -> {
            if (request.headers().contentType().filter(MediaType.APPLICATION_JSON::isCompatibleWith).isEmpty()) {
                return Mono.error(new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "提交未能处理，请刷新当前页面后重新填写并提交"));
            }
            var origins = request.headers().header("Origin");
            if (origins.size() > 1 || (!origins.isEmpty() && !sameOrigin(origins.getFirst(), request.uri()))
                || "cross-site".equalsIgnoreCase(request.headers().firstHeader("Sec-Fetch-Site"))) {
                return Mono.error(rejected());
            }
            var submitted = request.headers().header(HEADER);
            if (submitted.size() != 1 || submitted.getFirst().length() > 128) {
                return Mono.error(rejected());
            }
            return request.session().flatMap(session -> {
                String expected = session.getAttribute(SESSION_KEY);
                if (expected == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    submitted.getFirst().getBytes(StandardCharsets.UTF_8))) {
                    return Mono.error(rejected());
                }
                return Mono.empty();
            });
        });
    }

    private static boolean sameOrigin(String value, URI request) {
        try {
            var origin = URI.create(value);
            return origin.getScheme() != null && request.getScheme() != null
                && origin.getHost() != null && request.getHost() != null
                && origin.getUserInfo() == null && origin.getRawQuery() == null && origin.getRawFragment() == null
                && (origin.getRawPath() == null || origin.getRawPath().isEmpty())
                && origin.getScheme().equalsIgnoreCase(request.getScheme())
                && origin.getHost().equalsIgnoreCase(request.getHost()) && port(origin) == port(request);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }

    private static ResponseStatusException rejected() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "页面校验未通过，请刷新当前页面后重试");
    }

    public record Token(String token) { }
}
