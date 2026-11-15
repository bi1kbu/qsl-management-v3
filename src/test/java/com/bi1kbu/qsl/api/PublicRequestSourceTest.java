package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.LoopResources;

class PublicRequestSourceTest {
    @Test
    void haloNativeForwardingCanRewriteTheResolvedAddressWithoutChangingTheTcpPeer() {
        var loops = LoopResources.create("qsl-native-source-test", 1, true);
        var server = HttpServer.create().host("127.0.0.1").port(0).runOn(loops).forwarded(true)
            .handle((request, response) -> {
                var callbackPeer = new AtomicReference<String>();
                request.withConnection(connection -> callbackPeer.set(
                    ((InetSocketAddress) connection.channel().remoteAddress()).getAddress().getHostAddress()));
                String resolved = request.remoteAddress().getAddress().getHostAddress();
                String peer = ((InetSocketAddress) request.connectionRemoteAddress()).getAddress().getHostAddress();
                return response.sendString(Mono.just(resolved + "|" + peer + "|" + callbackPeer.get()));
            }).bindNow(Duration.ofSeconds(5));
        try {
            var client = HttpClient.newConnection().runOn(loops).remoteAddress(server::address);
            assertNativeAddresses(client, null, null, "127.0.0.1");
            assertNativeAddresses(client, "X-Forwarded-For", "203.0.113.99", "203.0.113.99");
            assertNativeAddresses(client, "Forwarded", "for=198.51.100.99", "198.51.100.99");
        } finally {
            server.disposeNow(Duration.ofSeconds(5));
            loops.disposeLater(Duration.ZERO, Duration.ofSeconds(5)).block(Duration.ofSeconds(5));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.1", "2001:db8::1"})
    void bothEntryPointsUseHalosResolvedAddressWithoutParsingForwardingHeadersAgain(String source) throws Exception {
        var address = new InetSocketAddress(InetAddress.getByName(source), 40000);
        var request = MockServerHttpRequest.post("/unused").remoteAddress(address)
            .header("X-Forwarded-For", "203.0.113.1, 203.0.113.2")
            .header("Forwarded", "for=203.0.113.3").header("X-Real-IP", "203.0.113.4").build();
        var functional = mock(ServerRequest.class);
        when(functional.remoteAddress()).thenReturn(Optional.of(address));
        assertThat(PublicRequestSource.of(request)).isEqualTo(address.getAddress().getHostAddress());
        assertThat(PublicRequestSource.of(functional)).isEqualTo(address.getAddress().getHostAddress());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"unresolved.example.invalid"})
    void aMissingOrUnresolvedHostAddressHasNoHeaderFallback(String unresolved) {
        InetSocketAddress address = unresolved == null ? null : InetSocketAddress.createUnresolved(unresolved, 40000);
        var builder = MockServerHttpRequest.post("/unused").header("X-Forwarded-For", "203.0.113.1");
        if (address != null) { builder.remoteAddress(address); }
        var functional = mock(ServerRequest.class);
        when(functional.remoteAddress()).thenReturn(Optional.ofNullable(address));
        unavailable(() -> PublicRequestSource.of(builder.build()));
        unavailable(() -> PublicRequestSource.of(functional));
    }

    private static void unavailable(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
    }

    private static void assertNativeAddresses(HttpClient client, String header, String value, String expectedResolved) {
        if (header != null) { client = client.headers(headers -> headers.set(header, value)); }
        String observed = client.get().uri("/").responseSingle((response, body) -> body.asString())
            .block(Duration.ofSeconds(5));
        assertThat(observed).isEqualTo(expectedResolved + "|127.0.0.1|127.0.0.1");
    }
}
