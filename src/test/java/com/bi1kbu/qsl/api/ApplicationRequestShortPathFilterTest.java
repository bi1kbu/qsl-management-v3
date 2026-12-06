package com.bi1kbu.qsl.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

class ApplicationRequestShortPathFilterTest {
    private static final String LEGACY_BASE = "/apis/api.qsl-management.bi1kbu.com/v1alpha1/";
    private static final String PUBLIC_BASE = "/apis/api.qsl.halo.run/v1alpha1/";
    private static final String QUERY = "callsignId=scope-a&cs=BG1ABC%2FP&r=%E5%8C%97%E4%BA%AC%20%26+73&embed=1&eid=frame-a";
    private final ApplicationRequestShortPathFilter filter = new ApplicationRequestShortPathFilter();

    @ParameterizedTest
    @CsvSource({
        "/online_eyeball,public-applications/online", "/oe,public-applications/online",
        LEGACY_BASE + "ONLINE_EYEBALL,public-applications/online", "/qsl_card,public-applications/qsl",
        "/rp,receipt", "/receipt_public,receipt", LEGACY_BASE + "receipt-public,receipt",
        "/EYEBALL,legacy-page/offline", "/eyeball,legacy-page/offline", "/eb,legacy-page/offline",
        LEGACY_BASE + "EYEBALL,legacy-page/offline", "/cards/page,cards/page", LEGACY_BASE + "cards/page,cards/page"
    })
    void publicAliasesKeepRawQueryWithOptionalTrailingSlash(String path, String page) {
        assertRoute(path, page, QUERY);
        assertRoute(path + "/", page, QUERY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/online_eyeball", "/oe", LEGACY_BASE + "ONLINE_EYEBALL",
        "/rp", "/receipt_public", LEGACY_BASE + "receipt-public", "/EYEBALL", "/eyeball", "/eb", LEGACY_BASE + "EYEBALL"})
    void legacyCardSuffixesAlwaysGoToTheUpgradeNotice(String path) {
        assertRoute(path + "/C1001", "legacy-page", QUERY);
        assertRoute(path + "/C1001/", "legacy-page", QUERY);
    }

    @Test
    void onlySupportedCardIdLengthsMatch() {
        String maximum = "/oe/" + "C".repeat(128);
        assertRoute(maximum, "legacy-page", QUERY);
        assertThat(apply(HttpMethod.GET, maximum + "C").getRequest().getPath().value()).isEqualTo(maximum + "C");
    }

    @ParameterizedTest
    @CsvSource({"/eyeball,cardId=LEGACY", "/oe,cid=LEGACY", LEGACY_BASE + "EYEBALL,cid=LEGACY",
        LEGACY_BASE + "ONLINE_EYEBALL,cardId=&cardId=LEGACY"})
    void oldQueryOnlyCardReferencesShowTheUpgradeNotice(String path, String query) {
        assertRoute(path, "legacy-page", query);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/rp", "/receipt_public", LEGACY_BASE + "receipt-public"})
    void oldReceiptQueryStaysOnReceiptSoTheBrowserCanCheckItsFragment(String path) {
        assertRoute(path, "receipt", "cardId=LEGACY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/qsl_card/extra", "/oe//", "/oe//card", "/rp/card//", "/eb/card/details",
        "/cards/page/card", "/eb/%2Fcard", "/eb/card%2Fmore", "/eb/card;id=1", "/eb/..", "/eyeballs",
        "/online_eyeball/.", LEGACY_BASE + "receipt-public/-", LEGACY_BASE + "receipt-public/-/confirm"})
    void unrelatedAndAmbiguousPathsRemainUntouched(String path) {
        assertThat(apply(HttpMethod.GET, path).getRequest().getPath().value()).isEqualTo(path);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/online_eyeball", "/oe", "/qsl_card", LEGACY_BASE + "ONLINE_EYEBALL",
        LEGACY_BASE + "receipt-public", LEGACY_BASE + "receipt-public/-/confirm", "/rp/CARD_01", "/eyeball",
        "/eb/CARD_01", "/cards/page", LEGACY_BASE + "cards/page"})
    void mutationsAreNeverRewritten(String path) {
        assertThat(apply(HttpMethod.POST, path).getRequest().getPath().value()).isEqualTo(path);
        assertThat(apply(HttpMethod.PATCH, path).getRequest().getPath().value()).isEqualTo(path);
    }

    private void assertRoute(String path, String page, String query) {
        var result = apply(HttpMethod.GET, path + "?" + query);
        assertThat(result.getRequest().getPath().value()).isEqualTo(PUBLIC_BASE + page);
        assertThat(result.getRequest().getURI().getRawQuery()).isEqualTo(query);
    }

    private ServerWebExchange apply(HttpMethod method, String path) {
        var captured = new AtomicReference<ServerWebExchange>();
        // The String overload collapses repeated slashes before the filter can inspect them.
        var uri = URI.create(path);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.method(method, uri).build());
        assertThat(exchange.getRequest().getPath().value()).isEqualTo(uri.getRawPath());
        filter.filter(exchange, value -> { captured.set(value); return Mono.empty(); }).block();
        return captured.get();
    }
}
