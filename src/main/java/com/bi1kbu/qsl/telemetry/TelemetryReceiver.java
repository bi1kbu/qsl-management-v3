package com.bi1kbu.qsl.telemetry;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

/** The disclosed destination is deployment configuration, never a request-supplied forwarding URL. */
@Component
public class TelemetryReceiver {
    private static final String API = "/apis/telemetry.qsl.halo.run/v1alpha1/sites/";
    private final String configuredUrl;
    private final WebClient http;

    @Autowired
    public TelemetryReceiver(@Value("${qsl.telemetry.receiver-url:https://bi1kbu.com}") String receiverUrl,
                             @Value("${qsl.telemetry.allow-loopback-http:false}") boolean allowLoopbackHttp) {
        this(receiverUrl, allowLoopbackHttp, WebClient.builder().codecs(codecs ->
            codecs.defaultCodecs().maxInMemorySize(16 * 1024)).build());
    }

    TelemetryReceiver(String receiverUrl, boolean allowLoopbackHttp, WebClient http) {
        this.configuredUrl = normalize(receiverUrl, allowLoopbackHttp);
        this.http = http;
    }

    public String configuredUrl() { return configuredUrl; }
    public boolean configured() { return configuredUrl != null; }

    public Mono<TelemetryModels.RemoteStatus> status(TelemetrySettings.Spec spec,
                                                    TelemetryCredentials.Credential credential) {
        return request(http.get().uri(uri(spec, "/status")), credential, TelemetryModels.RemoteStatus.class);
    }

    public Mono<TelemetryModels.RemoteStatus> participate(TelemetrySettings.Spec spec,
                                                         TelemetryCredentials.Credential credential) {
        var body = new TelemetryModels.Participation(TelemetryModels.PROTOCOL_VERSION, spec.registrationId(), spec.revision(), spec.siteUrl(),
            spec.enabled(), spec.included());
        return request(http.put().uri(uri(spec, "/participation")).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body), credential, TelemetryModels.RemoteStatus.class);
    }

    public Mono<TelemetryModels.Receipt> report(TelemetrySettings.Spec spec,
                                               TelemetryCredentials.Credential credential,
                                               TelemetryModels.Report report) {
        if (!TelemetryModels.sendable(report)) {
            return Mono.error(new IllegalArgumentException("统计报告缺少有效的协议或插件版本，不允许发送"));
        }
        return request(http.post().uri(uri(spec, "/reports")).contentType(MediaType.APPLICATION_JSON)
            .bodyValue(TelemetryReportBody.encode(report).getBytes(StandardCharsets.UTF_8)),
            credential, TelemetryModels.Receipt.class);
    }

    private URI uri(TelemetrySettings.Spec spec, String path) {
        if (configuredUrl == null || !configuredUrl.equals(spec.receiverUrl())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "统计接收方尚未配置或与已同意的接收方不同");
        }
        return URI.create(configuredUrl + API + spec.siteId() + path);
    }

    private <T> Mono<T> request(WebClient.RequestHeadersSpec<?> request,
                               TelemetryCredentials.Credential credential, Class<T> responseType) {
        return request.header("X-QSL-Telemetry-Key", credential.value()).accept(MediaType.APPLICATION_JSON)
            .exchangeToMono(response -> {
                int code = response.statusCode().value();
                if (code < 200 || code >= 300) {
                    return response.releaseBody().then(Mono.error(new RemoteFailure(code)));
                }
                return response.bodyToMono(responseType)
                    .switchIfEmpty(Mono.error(new IllegalStateException("统计接收端未返回回执")));
            }).timeout(Duration.ofSeconds(15));
    }

    static String normalize(String value, boolean allowLoopbackHttp) {
        if (value == null || value.isBlank()) { return null; }
        var uri = URI.create(value.strip());
        boolean loopback = allowLoopbackHttp && "http".equals(uri.getScheme())
            && ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()) || "[::1]".equals(uri.getHost()));
        if (!("https".equals(uri.getScheme()) || loopback) || uri.getHost() == null
            || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
            || uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) {
            throw new IllegalArgumentException("统计接收方须为无路径的 HTTPS Halo 地址");
        }
        return value.strip().replaceAll("/+$", "");
    }

    public static final class RemoteFailure extends RuntimeException {
        private final int status;
        RemoteFailure(int status) { super("统计接收端返回 HTTP " + status); this.status = status; }
        public int status() { return status; }
    }
}
