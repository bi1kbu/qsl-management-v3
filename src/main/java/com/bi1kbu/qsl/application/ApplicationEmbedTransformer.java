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
    private static final Pattern SHORTCODE = Pattern.compile("(?is)\\[(qsl-online-exchange-card|qsl-card)(?=\\s|\\])([^\\]]*)\\]");
    private static final Pattern ATTRIBUTE = Pattern.compile("(?i)(?:^|\\s)(callsignId|callSign|remarks)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))");
    private static final Pattern QUERY_CALL = Pattern.compile("[A-Z0-9/-]{3,64}");

    public String transform(String content) {
        if (content == null || content.isBlank()) { return content; }
        var matcher = SHORTCODE.matcher(content);
        var output = new StringBuilder();
        while (matcher.find()) {
            boolean online = matcher.group(1).equalsIgnoreCase("qsl-online-exchange-card");
            var uri = UriComponentsBuilder.fromPath(online ? "/online_eyeball" : "/apis/api.qsl.halo.run/v1alpha1/cards/page");
            String attributeText = matcher.group(2);
            var attributes = ATTRIBUTE.matcher(online ? attributeText : HtmlUtils.htmlUnescape(attributeText));
            while (attributes.find()) {
                String name = attributes.group(1);
                String value = attributes.group(2) != null ? attributes.group(2)
                    : attributes.group(3) != null ? attributes.group(3) : attributes.group(4);
                if (online) {
                    int limit = name.equalsIgnoreCase("remarks") ? 2000 : name.equalsIgnoreCase("callsignId") ? 128 : 64;
                    if (value.isBlank() || value.length() > limit) { continue; }
                    uri.queryParam(name.equalsIgnoreCase("callsignId") ? "callsignId"
                        : name.equalsIgnoreCase("callSign") ? "cs" : "r", value);
                } else if (name.equalsIgnoreCase("callsignId") && !value.isBlank()) {
                    uri.queryParam("callsignId", value);
                } else if (name.equalsIgnoreCase("callSign")) {
                    String call = value.strip().toUpperCase(Locale.ROOT);
                    if (QUERY_CALL.matcher(call).matches()) { uri.queryParam("cs", call); }
                }
            }
            String embedId = "qsl-application-" + UUID.randomUUID();
            String src = uri.queryParam("embed", "1").queryParam("eid", embedId).build().encode().toUriString();
            String title = online ? "线上换卡申请" : "QSL 卡片查询";
            String block = "<link rel=\"stylesheet\" href=\"/plugins/qsl-management/assets/application-embed.css\">"
                + "<div class=\"qsl-application-embed\"><iframe src=\"" + HtmlUtils.htmlEscape(src)
                + "\" data-qsl-embed-id=\"" + embedId + "\" loading=\"lazy\" referrerpolicy=\"no-referrer\""
                + " title=\"" + title + "\"></iframe></div>"
                + "<script src=\"/plugins/qsl-management/assets/application-embed.js\" defer></script>";
            matcher.appendReplacement(output, Matcher.quoteReplacement(block));
        }
        matcher.appendTail(output);
        return output.toString();
    }
}
