package com.bi1kbu.qsl.application;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

/** Existing public embeds keep instance identity separate from visitor prefill. */
@Component
public class ApplicationEmbedTransformer {
    private static final Pattern SHORTCODE = Pattern.compile("(?is)\\[(qsl-online-exchange-card|qsl-offline-exchange-card|qsl-receipt-card|qsl-card)(?=\\s|\\])([^\\]]*)\\]");
    private static final Pattern ATTRIBUTE = Pattern.compile("(?i)(?:^|\\s)(callsignId|callSign|remarks)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))");
    private static final Pattern LEGACY_ATTRIBUTE = Pattern.compile("(?i)(?:^|\\s)(cardId)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))");
    private static final Pattern RECEIPT_ATTRIBUTE = Pattern.compile("(?i)(?:^|\\s)(callsignId|cardId)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))");
    private static final Pattern LEGACY_CARD_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Pattern QUERY_CALL = Pattern.compile("[A-Z0-9/-]{3,64}");

    public String transform(String content) {
        if (content == null || content.isBlank()) { return content; }
        var matcher = SHORTCODE.matcher(content);
        var output = new StringBuilder();
        while (matcher.find()) {
            String shortcode = matcher.group(1).toLowerCase(Locale.ROOT);
            boolean online = shortcode.equals("qsl-online-exchange-card");
            boolean query = shortcode.equals("qsl-card");
            boolean receipt = shortcode.equals("qsl-receipt-card");
            String path = switch (shortcode) {
                case "qsl-online-exchange-card" -> "/online_eyeball";
                case "qsl-offline-exchange-card" -> "/eyeball";
                case "qsl-receipt-card" -> "/receipt_public";
                default -> "/apis/api.qsl.halo.run/v1alpha1/cards/page";
            };
            var uri = UriComponentsBuilder.fromPath(path);
            String attributeText = matcher.group(2);
            var attributes = (online || query ? ATTRIBUTE : receipt ? RECEIPT_ATTRIBUTE : LEGACY_ATTRIBUTE)
                .matcher(online ? attributeText : HtmlUtils.htmlUnescape(attributeText));
            while (attributes.find()) {
                String name = attributes.group(1);
                String value = attributes.group(2) != null ? attributes.group(2)
                    : attributes.group(3) != null ? attributes.group(3) : attributes.group(4);
                if (online) {
                    int limit = name.equalsIgnoreCase("remarks") ? 2000 : name.equalsIgnoreCase("callsignId") ? 128 : 64;
                    if (value.isBlank() || value.length() > limit) { continue; }
                    uri.queryParam(name.equalsIgnoreCase("callsignId") ? "callsignId"
                        : name.equalsIgnoreCase("callSign") ? "cs" : "r", value);
                } else if (query && name.equalsIgnoreCase("callsignId") && !value.isBlank()) {
                    uri.queryParam("callsignId", value);
                } else if (query && name.equalsIgnoreCase("callSign")) {
                    String call = value.strip().toUpperCase(Locale.ROOT);
                    if (QUERY_CALL.matcher(call).matches()) { uri.queryParam("cs", call); }
                } else if (receipt && name.equalsIgnoreCase("callsignId")) {
                    // The entry service resolves a blank default and rejects unavailable explicit instances.
                    uri.queryParam("callsignId", value);
                } else if (!query && LEGACY_CARD_ID.matcher(value.strip()).matches()) {
                    // Old card identifiers select the upgrade notice; they never grant receipt access.
                    uri.queryParam("cardId", value.strip());
                }
            }
            String embedId = "qsl-application-" + UUID.randomUUID();
            String src = uri.queryParam("embed", "1").queryParam("eid", embedId).build().encode().toUriString();
            String title = switch (shortcode) {
                case "qsl-online-exchange-card" -> "线上换卡申请";
                case "qsl-offline-exchange-card" -> "线下换卡确认";
                case "qsl-receipt-card" -> "收卡确认";
                default -> "QSL 卡片查询";
            };
            String block = "<link rel=\"stylesheet\" href=\"/plugins/qsl-management-v3/assets/application-embed.css\">"
                + "<div class=\"qsl-application-embed\"><iframe src=\"" + HtmlUtils.htmlEscape(src)
                + "\" data-qsl-embed-id=\"" + embedId + "\" loading=\"lazy\" referrerpolicy=\"no-referrer\""
                + " title=\"" + title + "\"></iframe></div>"
                + "<script src=\"/plugins/qsl-management-v3/assets/application-embed.js\" defer></script>";
            matcher.appendReplacement(output, Matcher.quoteReplacement(block));
        }
        matcher.appendTail(output);
        return output.toString();
    }
}
