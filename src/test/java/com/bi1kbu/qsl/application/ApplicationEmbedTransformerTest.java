package com.bi1kbu.qsl.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ApplicationEmbedTransformerTest {
    private final ApplicationEmbedTransformer transformer = new ApplicationEmbedTransformer();

    @Test
    void onlineShortcodeSeparatesInstanceFromVisitorPrefillAndPreservesItsHeightProtocol() {
        String result = transformer.transform("before [qsl-online-exchange-card callsignId=scope-a callSign=BG1ABC] after");
        assertThat(result).startsWith("before ").endsWith(" after")
            .contains("/online_eyeball?callsignId=scope-a&amp;cs=BG1ABC&amp;embed=1&amp;eid=qsl-application-",
                "data-qsl-embed-id=", "application-embed.js", "application-embed.css", "referrerpolicy=\"no-referrer\"")
            .doesNotContain("<script>", "style=", "/eyeball", "/ONLINE_EYEBALL");
    }

    @Test
    void attributesCannotInjectMarkupAndOldCardIdsDoNotBecomeAnApplicationPath() {
        String result = transformer.transform("[qsl-online-exchange-card callSign='BG1ABC\" onload=\"bad' cardId=C1001]");
        assertThat(result).doesNotContain("onload=\"bad", "<script>", "/C1001")
            .contains("/online_eyeball?", "embed=1");
    }

    @Test
    void offlineUnknownAndOrdinaryContentRemainUnchanged() {
        String content = "[qsl-offline-exchange-card] [qsl-online-exchange-card-extra] [qsl-card] 普通内容";
        assertThat(transformer.transform(content)).isEqualTo(content);
        assertThat(transformer.transform(null)).isNull();
    }

    @Test
    void eachEmbedGetsItsOwnIdentifier() {
        String result = transformer.transform("[qsl-online-exchange-card] [qsl-online-exchange-card]");
        var matcher = java.util.regex.Pattern.compile("data-qsl-embed-id=\"([^\"]+)\"").matcher(result);
        assertThat(matcher.find()).isTrue();
        String first = matcher.group(1);
        assertThat(matcher.find()).isTrue();
        assertThat(matcher.group(1)).isNotEqualTo(first);
    }
}
