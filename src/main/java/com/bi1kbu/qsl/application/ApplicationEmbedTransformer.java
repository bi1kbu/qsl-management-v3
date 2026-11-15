package com.bi1kbu.qsl.application;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

/** Keeps the established online shortcode, while treating instance identity and visitor prefill separately. */
@Component
public class ApplicationEmbedTransformer {
    private static final Pattern SHORTCODE = Pattern.compile("(?is)\\[qsl-online-exchange-card(?=\\s|\\])([^\\]]*)\\]");
    private static final Pattern ATTRIBUTE = Pattern.compile("(?i)\\b(callsignId|callSign|remarks)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s]+))");

    public String transform(String content) {
        if (content == null || content.isBlank()) { return content; }
        var matcher = SHORTCODE.matcher(content);
        var output = new StringBuilder();
        while (matcher.find()) {
            var uri = UriComponentsBuilder.fromPath("/online_eyeball");
            var attributes = ATTRIBUTE.matcher(matcher.group(1));
            while (attributes.find()) {
                String name = attributes.group(1);
                String value = attributes.group(2) != null ? attributes.group(2)
                    : attributes.group(3) != null ? attributes.group(3) : attributes.group(4);
                int limit = name.equalsIgnoreCase("remarks") ? 2000 : name.equalsIgnoreCase("callsignId") ? 128 : 64;
                if (value.isBlank() || value.length() > limit) { continue; }
                uri.queryParam(name.equalsIgnoreCase("callsignId") ? "callsignId"
                    : name.equalsIgnoreCase("callSign") ? "cs" : "r", value);
            }
            String embedId = "qsl-application-" + UUID.randomUUID();
            String src = uri.queryParam("embed", "1").queryParam("eid", embedId).build().encode().toUriString();
            String block = "<link rel=\"stylesheet\" href=\"/plugins/qsl-management/assets/application-embed.css\">"
                + "<div class=\"qsl-application-embed\"><iframe src=\"" + HtmlUtils.htmlEscape(src)
                + "\" data-qsl-embed-id=\"" + embedId + "\" loading=\"lazy\" referrerpolicy=\"no-referrer\""
                + " title=\"线上换卡申请\"></iframe></div>"
                + "<script src=\"/plugins/qsl-management/assets/application-embed.js\" defer></script>";
            matcher.appendReplacement(output, Matcher.quoteReplacement(block));
        }
        matcher.appendTail(output);
        return output.toString();
    }
}
