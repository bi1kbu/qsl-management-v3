package com.bi1kbu.qsl.eqsl.qrz;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** Bounded transport shared by the two fixed-host QRZ clients; never follows a redirect. */
final class QrzHttp {
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    static final String XML_URL = "https://xmldata.qrz.com/xml/current/";
    private final WebClient client;

    QrzHttp() {
        this.client = WebClient.builder().clientConnector(new JdkClientHttpConnector(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build())).build();
    }
    QrzHttp(ExchangeFunction exchange) { this.client = WebClient.builder().exchangeFunction(exchange).build(); }

    Mono<String> xml(MultiValueMap<String, String> form) {
        return read(client.post().uri(XML_URL).contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData(form)), true);
    }
    Mono<String> html(String callsign, String cookie) {
        var request = client.get().uri(builder -> builder.scheme("https").host("www.qrz.com")
            .pathSegment("db", callsign).build());
        if (cookie != null) { request.header("Cookie", cookie); }
        return read(request, false);
    }

    private Mono<String> read(WebClient.RequestHeadersSpec<?> request, boolean xml) {
        int limit = xml ? 512 * 1024 : 2 * 1024 * 1024;
        return request.header("User-Agent", "QSL-Management/3.0")
            .accept(xml ? MediaType.APPLICATION_XML : MediaType.TEXT_HTML)
            .exchangeToMono(response -> {
                int status = response.statusCode().value();
                if (status == 401) { return Mono.error(xml
                    ? failure(HttpStatus.BAD_GATEWAY, "QRZ要求重新登录，请更新对应凭据") : new WebSessionExpired()); }
                if (status == 403 || status == 429) {
                    return Mono.error(failure(HttpStatus.BAD_GATEWAY, "QRZ拒绝或限制访问，本次已停止查询"));
                }
                if (status >= 300 && status < 400) {
                    if (!xml && redirectsToWebLogin(response.headers().asHttpHeaders().getFirst(HttpHeaders.LOCATION))) {
                        return Mono.error(new WebSessionExpired());
                    }
                    return Mono.error(failure(HttpStatus.BAD_GATEWAY, "QRZ返回跳转，无法确认登录或资料页面，本次已停止查询"));
                }
                if (status != 200) { return Mono.error(failure(HttpStatus.BAD_GATEWAY, "QRZ远程请求失败（HTTP " + status + "）")); }
                MediaType type = response.headers().contentType().orElse(null);
                boolean accepted = type != null && (xml
                    ? type.isCompatibleWith(MediaType.APPLICATION_XML) || type.isCompatibleWith(MediaType.TEXT_XML)
                    : type.isCompatibleWith(MediaType.TEXT_HTML) || type.isCompatibleWith(MediaType.APPLICATION_XHTML_XML));
                if (!accepted) { return Mono.error(failure(HttpStatus.BAD_GATEWAY, "QRZ返回的内容类型不符合所选读取方式")); }
                if (response.headers().contentLength().orElse(0) > limit) {
                    return Mono.error(failure(HttpStatus.BAD_GATEWAY, "QRZ响应超过内部读取上限"));
                }
                return DataBufferUtils.join(response.bodyToFlux(DataBuffer.class), limit)
                    .switchIfEmpty(Mono.error(failure(HttpStatus.BAD_GATEWAY, "QRZ返回空响应")))
                    .map(buffer -> {
                        try {
                            byte[] bytes = new byte[buffer.readableByteCount()];
                            buffer.read(bytes);
                            var charset = type.getCharset() == null ? StandardCharsets.UTF_8 : type.getCharset();
                            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                        } catch (java.nio.charset.CharacterCodingException error) {
                            throw failure(HttpStatus.BAD_GATEWAY, "QRZ响应字符编码无效");
                        } finally { DataBufferUtils.release(buffer); }
                    });
            }).timeout(REQUEST_TIMEOUT)
            // Transport exceptions can include headers, request bodies or URIs. Do not retain them.
            .onErrorMap(error -> error instanceof ResponseStatusException ? error
                : failure(HttpStatus.BAD_GATEWAY, "QRZ网络请求失败、超时或响应超过读取上限"));
    }

    private static boolean redirectsToWebLogin(String location) {
        if (location == null) { return false; }
        try {
            var target = URI.create("https://www.qrz.com/db/").resolve(location).normalize();
            String path = target.getPath();
            return "https".equalsIgnoreCase(target.getScheme()) && "www.qrz.com".equalsIgnoreCase(target.getHost())
                && target.getUserInfo() == null && (target.getPort() == -1 || target.getPort() == 443)
                && path != null && (path.equals("/login") || path.startsWith("/login/"));
        } catch (IllegalArgumentException malformed) { return false; }
    }

    static final class WebSessionExpired extends ResponseStatusException {
        WebSessionExpired() { super(HttpStatus.BAD_GATEWAY, "QRZ 网页会话已过期，请重新登录或更新 Cookie。"); }
    }

    static ResponseStatusException failure(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
    static ResponseStatusException parseFailure(QrzEmailParseException error) {
        String message = switch (error.reason()) {
            case LOGIN_REQUIRED -> "QRZ会话无效或要求登录，请更新对应凭据";
            case ACCESS_RESTRICTED -> "QRZ限制访问或订阅权限不足，本次已停止查询";
            case RESOURCE_LIMIT -> "QRZ资料超过内部解析上限";
            case REMOTE_ERROR -> "QRZ返回查询错误，请核对呼号和账号状态";
            case INVALID_RESPONSE -> "QRZ返回内容无法确认为所请求的资料";
        };
        return failure(HttpStatus.BAD_GATEWAY, message);
    }
}
