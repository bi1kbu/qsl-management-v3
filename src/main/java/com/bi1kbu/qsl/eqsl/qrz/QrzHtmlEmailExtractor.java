package com.bi1kbu.qsl.eqsl.qrz;

import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.ACCESS_RESTRICTED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.INVALID_RESPONSE;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.LOGIN_REQUIRED;
import static com.bi1kbu.qsl.eqsl.qrz.QrzEmailParseException.Reason.RESOURCE_LIMIT;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;

/**
 * Extracts evidence from supplied HTML, not a verified QRZ profile. The future HTTP adapter must
 * establish response status and profile identity. This does not execute scripts, fetch resources,
 * evaluate external CSS, decode obfuscation or join email fragments across separate text nodes.
 */
public final class QrzHtmlEmailExtractor {
    public static final int MAX_HTML_CHARS = 1_048_576;
    private static final int MAX_ELEMENTS = 20_000;
    private static final int MAX_DEPTH = 64;
    private static final Pattern HTML = Pattern.compile(
        "<(?:html|body|main|section|article|div|p|table|a|h[1-6])(?:\\s|>)", Pattern.CASE_INSENSITIVE);
    private static final Pattern EMAIL = Pattern.compile(
        "(?<![\\p{L}\\p{N}.!#$%&'*+/=?^_`{|}~@-])"
            + "[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9.-]+"
            + "(?![\\p{L}\\p{N}_@-])");
    private static final Pattern HIDDEN_STYLE = Pattern.compile(
        "(?:^|;)\\s*(?:display\\s*:\\s*none|visibility\\s*:\\s*(?:hidden|collapse)"
            + "|content-visibility\\s*:\\s*hidden|opacity\\s*:\\s*0(?:\\.0*)?)"
            + "\\s*(?:!important\\s*)?(?:;|$)", Pattern.CASE_INSENSITIVE);
    private static final Set<String> CONTEXT_BLOCKS = Set.of(
        "p", "li", "tr", "dt", "dd", "div", "section", "article", "address", "main", "body");

    public QrzEmailCandidates extract(String html) {
        var document = checkedDocument(html);
        Element body = document.body();
        var candidates = new QrzEmailParsing();
        Set<String> notices = new LinkedHashSet<>();
        for (var element : body.getAllElements()) {
            if (element.normalName().equals("a")
                && element.attr("href").strip().regionMatches(true, 0, "mailto:", 0, 7)) {
                mailto(element, candidates, notices);
            }
            for (TextNode node : element.textNodes()) {
                var matcher = EMAIL.matcher(node.getWholeText());
                while (matcher.find()) {
                    String original = matcher.group();
                    // A sentence's trailing period is not part of the domain.
                    while (original.endsWith(".")) {
                        original = original.substring(0, original.length() - 1);
                    }
                    String address = candidateMailbox(original, notices,
                        "An invalid email-like value in visible text was skipped");
                    if (address != null) {
                        candidates.add(address, evidence(element,
                            QrzEmailCandidates.Location.HTML_VISIBLE_TEXT, original, address));
                    }
                }
            }
        }
        return candidates.result(QrzEmailCandidates.Source.PROVIDED_HTML, List.copyOf(notices));
    }

    static org.jsoup.nodes.Document checkedDocument(String html) {
        QrzEmailParsing.input(html, MAX_HTML_CHARS);
        if (!HTML.matcher(html).find()) { throw new QrzEmailParseException(INVALID_RESPONSE); }
        var document = Jsoup.parse(html);
        if (document.getAllElements().size() > MAX_ELEMENTS) { throw new QrzEmailParseException(RESOURCE_LIMIT); }
        for (var element : document.getAllElements()) {
            if (element.parents().size() > MAX_DEPTH) { throw new QrzEmailParseException(RESOURCE_LIMIT); }
        }
        document.select("script, style, template, noscript, head meta, input[type=hidden]").remove();
        for (var element : document.getAllElements()) {
            if (element.hasAttr("hidden") || "true".equalsIgnoreCase(element.attr("aria-hidden"))
                || HIDDEN_STYLE.matcher(element.attr("style")).find()) { element.remove(); }
        }
        Element body = document.body();
        checkAccess(document.title(), body);
        if (body.childrenSize() == 0 || body.wholeText().isBlank() && body.select("a[href]").isEmpty()) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        return document;
    }

    private static void mailto(Element link, QrzEmailParsing candidates, Set<String> notices) {
        String href = link.attr("href").strip();
        int query = href.indexOf('?');
        String rawRecipients = href.substring(7, query < 0 ? href.length() : query);
        if (rawRecipients.isBlank()) {
            notices.add("A mailto link without an explicit recipient was skipped");
            return;
        }
        if (rawRecipients.indexOf('#') >= 0) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        final String recipients;
        try {
            // URLDecoder is a form decoder; protect literal '+' used in email local parts.
            recipients = URLDecoder.decode(rawRecipients.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        // Charset decoding must not turn malformed percent-encoded bytes into an accepted mailbox.
        if (recipients.indexOf('\uFFFD') >= 0
            || recipients.chars().anyMatch(character -> character < 32 || character == 127)) {
            throw new QrzEmailParseException(INVALID_RESPONSE);
        }
        for (String value : recipients.split(",", -1)) {
            String address = candidateMailbox(value, notices, "An invalid mailbox in a mailto link was skipped");
            if (address != null) {
                candidates.add(address, evidence(link, QrzEmailCandidates.Location.HTML_MAILTO,
                    "mailto:" + rawRecipients, address));
            }
        }
    }

    private static String candidateMailbox(String value, Set<String> notices, String invalidNotice) {
        try {
            return QrzEmailParsing.mailbox(value);
        } catch (QrzEmailParseException error) {
            if (error.reason() != INVALID_RESPONSE) {
                throw error;
            }
            // A malformed item in free-form HTML does not invalidate other explicit candidates.
            notices.add(invalidNotice);
            return null;
        }
    }

    private static QrzEmailCandidates.Evidence evidence(Element element,
                                                        QrzEmailCandidates.Location location,
                                                        String originalValue, String address) {
        Element block = element;
        while (block.parent() != null && !CONTEXT_BLOCKS.contains(block.normalName())) {
            block = block.parent();
        }
        String context = block.wholeText();
        return new QrzEmailCandidates.Evidence(location, section(element), originalValue,
            QrzEmailParsing.excerpt(context, Math.max(0, context.indexOf(address))));
    }

    private static String section(Element element) {
        for (Element current = element; current != null; current = current.parent()) {
            if (current.normalName().equals("tr")) {
                Element label = current.selectFirst("th");
                if (label != null) {
                    return QrzEmailParsing.excerpt(label.wholeText(), 0);
                }
            }
            for (Element sibling = current.previousElementSibling(); sibling != null;
                 sibling = sibling.previousElementSibling()) {
                if (sibling.normalName().matches("h[1-6]")) {
                    return QrzEmailParsing.excerpt(sibling.wholeText(), 0);
                }
            }
            if (current.hasAttr("aria-label")) {
                return QrzEmailParsing.excerpt(current.attr("aria-label"), 0);
            }
        }
        return "";
    }

    private static void checkAccess(String title, Element body) {
        String heading = (title + " " + body.select("h1, h2").text()).toLowerCase(Locale.ROOT);
        String text = body.text().toLowerCase(Locale.ROOT);
        if (heading.contains("access denied") || heading.contains("just a moment")
            || heading.contains("verify you are human") || heading.contains("security check")
            || heading.contains("captcha") || heading.contains("访问受限") || heading.contains("验证码")
            || !body.select(".g-recaptcha, .h-captcha, .cf-turnstile, #challenge-form").isEmpty()) {
            throw new QrzEmailParseException(ACCESS_RESTRICTED);
        }
        if (!body.select("input[type=password]").isEmpty()
            || heading.matches(".*\\b(?:log\\s*in|sign\\s*in)\\b.*")
            || heading.contains("登录") || text.contains("login required")
            || text.contains("log in to view") || text.contains("sign in to view")
            || text.contains("please login") || text.contains("请先登录")) {
            throw new QrzEmailParseException(LOGIN_REQUIRED);
        }
    }
}
