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
    void onlineLegacyReferenceSelectsTheSameNoticeAsTheOldLink() {
        String result = transformer.transform("[qsl-online-exchange-card callSign=BA1XYZ cardId=&quot; C1002 &quot;]");
        assertThat(result).contains("/online_eyeball?cs=BA1XYZ&amp;cardId=C1002&amp;embed=1")
            .doesNotContain("/C1002");
        assertThat(transformer.transform("[qsl-card cardId=C1002]")).doesNotContain("cardId=", "r=C1002");
    }

    @Test
    void onlineRemarksRoundTripThroughHtmlAndFormDecoding() {
        String result = transformer.transform("[qsl-online-exchange-card remarks=&quot;中文 A+B &amp; C %2B #1 cardId=C1002&quot;]");
        String encoded = result.split("[?]r=")[1].split("&amp;embed=")[0];
        assertThat(java.net.URLDecoder.decode(encoded, java.nio.charset.StandardCharsets.UTF_8))
            .isEqualTo("中文 A+B & C %2B #1 cardId=C1002");
        assertThat(result).doesNotContain("&amp;cardId=");
        assertThat(transformer.transform("[qsl-online-exchange-card remarks='&amp;amp;']"))
            .contains("?r=%26amp;");
    }

    @Test
    void attributesCannotInjectMarkupAndOldCardIdsDoNotBecomeAnApplicationPath() {
        String result = transformer.transform("[qsl-online-exchange-card callSign='BG1ABC\" onload=\"bad' cardId=C1001]");
        assertThat(result).doesNotContain("onload=\"bad", "<script>", "/C1001")
            .contains("/online_eyeball?", "embed=1");
    }

    @Test
    void unknownShortcodesAndOrdinaryContentRemainUnchanged() {
        String content = "[qsl-offline-exchange-card-extra] [qsl-receipt-card-extra] "
            + "[qsl-online-exchange-card-extra] [qsl-card-extra] 普通内容";
        assertThat(transformer.transform(content)).isEqualTo(content);
        assertThat(transformer.transform(null)).isNull();
    }

    @Test
    void receiptShortcodeEmbedsTheExistingPageWithoutPublishingACapability() {
        String result = transformer.transform("前文 [qsl-receipt-card token=secret parcelId=parcel-1 "
            + "groupId=group-1 url=https://example.com receiptLink=private-link callSign=BG1ABC] 后文");
        assertThat(result).startsWith("前文 ").endsWith(" 后文")
            .contains("/receipt_public?embed=1&amp;eid=qsl-application-", "title=\"收卡确认\"",
                "referrerpolicy=\"no-referrer\"", "application-embed.js", "application-embed.css")
            .doesNotContain("secret", "parcel-1", "group-1", "example.com", "private-link", "BG1ABC", "<script>", "style=");
    }

    @Test
    void receiptShortcodePassesOnlyTheOptionalSenderInstanceAndLegacyNoticeReference() {
        String result = transformer.transform("[qsl-receipt-card callsignId=&quot;scope-a&quot; cardId='OLD-1' "
            + "callSign=BG1ABC groupId=private-group token=secret]");
        assertThat(result).contains("/receipt_public?callsignId=scope-a&amp;cardId=OLD-1&amp;embed=1&amp;eid=")
            .doesNotContain("BG1ABC", "private-group", "secret");
        assertThat(transformer.transform("[qsl-receipt-card callsignId='']"))
            .contains("/receipt_public?callsignId=&amp;embed=1");
        assertThat(transformer.transform("[qsl-receipt-card callsignId='missing-instance']"))
            .contains("callsignId=missing-instance");
        assertThat(transformer.transform("[qsl-receipt-card callsignId='x\" onload=\"bad']"))
            .contains("callsignId=x%22%20onload%3D%22bad")
            .doesNotContain("onload=\"bad");
        assertThat(transformer.transform("[qsl-receipt-card data-callsignId=other]"))
            .contains("/receipt_public?embed=1").doesNotContain("callsignId=other");
    }

    @Test
    void offlineShortcodeEmbedsTheExistingOfflineNoticeWithoutOpeningAClaim() {
        String result = transformer.transform("[qsl-offline-exchange-card callsignId=scope-a "
            + "callSign=BG1ABC activityId=activity-1 token=secret]");
        assertThat(result).contains("/eyeball?embed=1&amp;eid=qsl-application-", "title=\"线下换卡确认\"")
            .doesNotContain("scope-a", "BG1ABC", "activity-1", "secret", "<script>", "style=");
    }

    @Test
    void legacyCardAttributesOnlySelectTheUpgradeNoticeAndCannotInjectMarkup() {
        String receipt = transformer.transform("[QSL-RECEIPT-CARD cardId=&quot; C1001 &quot;]");
        assertThat(receipt).contains("/receipt_public?cardId=C1001&amp;embed=1&amp;eid=")
            .doesNotContain("/C1001", "#");
        String offline = transformer.transform("[qsl-offline-exchange-card cardId='OLD-1']");
        assertThat(offline).contains("/eyeball?cardId=OLD-1&amp;embed=1&amp;eid=")
            .doesNotContain("/OLD-1", "#");
        for (String name : new String[] {"qsl-receipt-card", "qsl-offline-exchange-card", "qsl-online-exchange-card"}) {
            assertThat(transformer.transform("[" + name + " cardId='x\" onload=\"bad']"))
                .contains("?embed=1&amp;eid=").doesNotContain("cardId=", "onload=");
            assertThat(transformer.transform("[" + name + " data-cardId=C1001 cardId=" + "x".repeat(129) + "]"))
                .contains("?embed=1&amp;eid=").doesNotContain("cardId=", "C1001");
        }
    }

    @Test
    void plainQueryShortcodeUsesTheDefaultEntryInExistingContent() {
        String result = transformer.transform("前文 <p>[qsl-card]</p> 后文");
        assertThat(result).startsWith("前文 ").endsWith(" 后文")
            .contains("/apis/api.qsl.halo.run/v1alpha1/cards/page?embed=1&amp;eid=",
                "title=\"QSL 卡片查询\"", "application-embed.js", "application-embed.css", "loading=\"lazy\"")
            .doesNotContain("callsignId=", "cs=", "<script>", "style=");
    }

    @Test
    void queryShortcodeSeparatesScopeAndFullCallsignAndIgnoresOtherAttributes() {
        String result = transformer.transform("[QSL-CARD callsignId='scope-a' callSign=&quot; bg1abc/p &quot; remarks=x]");
        assertThat(result).contains("/cards/page?callsignId=scope-a&amp;cs=BG1ABC/P&amp;embed=1&amp;eid=")
            .doesNotContain("&amp;r=x");
        assertThat(transformer.transform("[qsl-card data-callsignId=a callSign='A\" onload=bad']"))
            .contains("/cards/page?embed=1&amp;eid=").doesNotContain("callsignId=", "cs=", "onload=");
    }

    @Test
    void eachEmbedGetsItsOwnIdentifier() {
        String result = transformer.transform("[qsl-online-exchange-card] [qsl-card] "
            + "[qsl-receipt-card] [qsl-offline-exchange-card]");
        var matcher = java.util.regex.Pattern.compile("data-qsl-embed-id=\"([^\"]+)\"").matcher(result);
        var identifiers = new java.util.HashSet<String>();
        while (matcher.find()) { assertThat(identifiers.add(matcher.group(1))).isTrue(); }
        assertThat(identifiers).hasSize(4);
    }
}
