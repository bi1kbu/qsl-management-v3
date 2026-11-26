package com.bi1kbu.qsl.api;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Optional;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ResponseStatusException;

/** Uses Halo's resolved address. Deployment must control forwarding headers and prevent public direct access. */
public final class PublicRequestSource {
    private PublicRequestSource() { }

    static String of(ServerHttpRequest request) {
        return address(Optional.ofNullable(request.getRemoteAddress()));
    }

    public static String of(ServerRequest request) { return address(request.remoteAddress()); }

    private static String address(Optional<InetSocketAddress> address) {
        return address.map(InetSocketAddress::getAddress).map(InetAddress::getHostAddress)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "暂时无法识别请求来源，请稍后重试"));
    }
}
