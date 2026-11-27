package com.bi1kbu.qsl.eqsl.qrz;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jsoup.Jsoup;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** A single password-login attempt with an isolated cookie jar and the fixed QRZ HTTPS origin. */
@Component
public class QrzWebLogin {
    private static final URI ORIGIN = URI.create("https://www.qrz.com/");
    private static final URI LOGIN = ORIGIN.resolve("login");
    private static final URI HANDSHAKE = ORIGIN.resolve("login-handshake");
    private static final Pattern TICKET = Pattern.compile("'loginTicket'\\s*:\\s*'([a-fA-F0-9]{32})'");
    private static final Set<String> SESSION_NAMES = Set.of("qz_userid", "xf_session");
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final int MAX_BYTES = 512 * 1024;
    private final Function<CookieManager, WebClient> connection;

    public QrzWebLogin() {
        this(cookies -> WebClient.builder().clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder()
            .cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(8))
            .build())).build());
    }

    QrzWebLogin(Function<CookieManager, WebClient> connection) { this.connection = connection; }

    Mono<String> cookie(String username, String password) {
        return Mono.defer(() -> {
            var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
            var client = connection.apply(cookies);
            return read(client.get().uri(LOGIN).accept(MediaType.TEXT_HTML)).flatMap(page -> {
                if (page.status() != 200) { throw unavailable(); }
                var form = loginForm(page.body());
                Set<String> anonymous = identityCookies(cookies);
                return handshake(client, form.ticket(), username, null)
                    .then(Mono.defer(() -> handshake(client, form.ticket(), username, password)))
                    .then(Mono.defer(() -> submit(client, form, username, password)))
                    .map(response -> {
                        validateFinal(response);
                        var established = identityCookies(cookies);
                        if (established.isEmpty() || anonymous.containsAll(established)) {
                            throw QrzHttp.failure(HttpStatus.BAD_GATEWAY,
                                "QRZ 未签发可用会话，请在 QRZ 登录后手工填入 Cookie");
                        }
                        String cookie = profileCookies(cookies).stream().map(QrzWebLogin::pair)
                            .collect(Collectors.joining("; "));
                        QrzCredentials.validateCookie(cookie);
                        return cookie;
                    });
            });
        }).timeout(Duration.ofSeconds(30))
            .onErrorMap(error -> error instanceof ResponseStatusException ? error : unavailable());
    }

    private static LoginForm loginForm(String html) {
        var document = Jsoup.parse(html);
        var forms = document.select("form#login-form");
        if (forms.size() != 1 || !(forms.first().attr("action").equals(LOGIN.toString())
            || forms.first().attr("action").equals("/login"))) { throw unavailable(); }
        var tickets = new HashSet<String>();
        for (var script : document.select("script:not([src])")) {
            var matches = TICKET.matcher(script.data());
            while (matches.find()) { tickets.add(matches.group(1)); }
        }
        if (tickets.size() != 1) { throw unavailable(); }
        var values = new LinkedMultiValueMap<String, String>();
        for (String name : List.of("nojs", "login_ref", "target", "flush")) {
            var input = forms.first().select("input[type=hidden][name=" + name + "]");
            if (input.size() != 1 || input.first().val().length() > 1024) { throw unavailable(); }
            values.add(name, input.first().val());
        }
        // A destination is only needed to complete the QRZ form. Keep the redirect inside its site.
        values.set("target", "/");
        return new LoginForm(tickets.iterator().next(), values);
    }

    private static Mono<Void> handshake(WebClient client, String ticket, String username, String password) {
        var data = new LinkedMultiValueMap<String, String>();
        data.add("loginTicket", ticket);
        data.add("username", username);
        data.add("step", password == null ? "1" : "2");
        if (password != null) { data.add("password", password); }
        return read(client.post().uri(HANDSHAKE).accept(MediaType.APPLICATION_JSON)
            .header("X-Requested-With", "XMLHttpRequest").header("Referer", LOGIN.toString())
            .body(BodyInserters.fromFormData(data))).doOnNext(response -> {
                // QRZ's web client expects JSON even when the handshake labels it text/html.
                if (response.status() != 200 || !(response.type().isCompatibleWith(MediaType.APPLICATION_JSON)
                    || response.type().isCompatibleWith(MediaType.TEXT_HTML))) {
                    throw unavailable();
                }
                var decision = JSON.readTree(response.body());
                if (decision == null || !decision.isObject() || !decision.path("error").isBoolean()) { throw unavailable(); }
                if (decision.path("twofactor").asBoolean(false)) { throw manualVerification(); }
                if (decision.path("error").asBoolean(false)) {
                    throw QrzHttp.failure(HttpStatus.BAD_GATEWAY, "QRZ 登录未通过，请核对用户名和密码或手工填入 Cookie");
                }
            }).then();
    }

    private static Mono<Response> submit(WebClient client, LoginForm form, String username, String password) {
        var data = form.values();
        data.add("username", username);
        data.add("password", password);
        return read(client.post().uri(LOGIN).accept(MediaType.TEXT_HTML).header("Referer", LOGIN.toString())
            .body(BodyInserters.fromFormData(data)));
    }

    private static void validateFinal(Response response) {
        if (response.status() == 302 || response.status() == 303) {
            if (response.location() == null) { throw unavailable(); }
            var target = ORIGIN.resolve(response.location());
            if (!"https".equals(target.getScheme()) || !ORIGIN.getHost().equals(target.getHost())
                || target.getPort() != -1 || target.getUserInfo() != null
                || target.getPath() == null || target.getPath().startsWith("/login")) { throw manualVerification(); }
        } else if (response.status() != 200 || !response.type().isCompatibleWith(MediaType.TEXT_HTML)
            || !Jsoup.parse(response.body()).select("#login-form, #challenge-form, .g-recaptcha, .h-captcha").isEmpty()) {
            throw manualVerification();
        }
    }

    private static Mono<Response> read(WebClient.RequestHeadersSpec<?> request) {
        return request.header("User-Agent", "QSL-Management/3.0").exchangeToMono(response -> {
            int status = response.statusCode().value();
            if (status == 403 || status == 429) { return Mono.error(manualVerification()); }
            var type = response.headers().contentType().orElse(MediaType.APPLICATION_OCTET_STREAM);
            var location = response.headers().asHttpHeaders().getLocation();
            return DataBufferUtils.join(response.bodyToFlux(DataBuffer.class), MAX_BYTES)
                .map(buffer -> {
                    try { return buffer.toString(StandardCharsets.UTF_8); }
                    finally { DataBufferUtils.release(buffer); }
                }).defaultIfEmpty("").map(body -> new Response(status, type, location, body));
        });
    }

    private static List<HttpCookie> profileCookies(CookieManager cookies) {
        return cookies.getCookieStore().get(ORIGIN.resolve("db/"))
            .stream().filter(cookie -> !cookie.hasExpired() && cookie.getPath() != null
                && (cookie.getPath().equals("/") || cookie.getPath().equals("/db") || cookie.getPath().equals("/db/")))
            .toList();
    }

    private static Set<String> identityCookies(CookieManager cookies) {
        return profileCookies(cookies).stream().filter(cookie -> SESSION_NAMES.contains(cookie.getName()))
            .filter(cookie -> !cookie.getValue().isBlank()).map(QrzWebLogin::pair).collect(Collectors.toSet());
    }

    private static String pair(HttpCookie cookie) { return cookie.getName() + "=" + cookie.getValue(); }
    private static ResponseStatusException unavailable() {
        return QrzHttp.failure(HttpStatus.BAD_GATEWAY, "无法完成 QRZ 网页登录，可在 QRZ 登录后手工填入 Cookie");
    }
    private static ResponseStatusException manualVerification() {
        return QrzHttp.failure(HttpStatus.CONFLICT, "QRZ 要求在网页完成登录或二次验证，请登录后手工填入 Cookie");
    }
    private record LoginForm(String ticket, LinkedMultiValueMap<String, String> values) {
        @Override public String toString() { return "LoginForm[redacted]"; }
    }
    private record Response(int status, MediaType type, URI location, String body) {
        @Override public String toString() { return "Response[redacted]"; }
    }
}
