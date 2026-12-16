package com.bi1kbu.qsl.eqsl.qrz;

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Pattern;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

@Component
public class QrzWebClient {
    private static final Pattern HOVER_PROMPT = Pattern.compile("use mouse to view\\.*", Pattern.CASE_INSENSITIVE);
    private final QrzHttp http;
    private final QrzHtmlEmailExtractor extractor = new QrzHtmlEmailExtractor();
    private final QrzHtmlProfileExtractor profiles = new QrzHtmlProfileExtractor();

    public QrzWebClient() { http = new QrzHttp(); }
    QrzWebClient(ExchangeFunction exchange) { http = new QrzHttp(exchange); }

    Mono<QrzLookup> lookup(String callsign, QrzCredentials.Credential credential) {
        return http.html(callsign, credential.value).map(html -> {
            // Let the bounded parser reject login/challenge pages before considering identity.
            var document = QrzHtmlEmailExtractor.checkedDocument(html);
            if (!identifiesProfile(document, callsign)) {
                if (reportsNoSearchResults(document, callsign)) {
                    throw QrzHttp.failure(HttpStatus.NOT_FOUND, "QRZ 未找到呼号 " + callsign + "，请核对呼号。");
                }
                throw QrzHttp.failure(HttpStatus.BAD_GATEWAY, "无法确认QRZ页面主体呼号，请改用官方XML或人工核对");
            }
            // A profile's introduction, not navigation/footer links, is the evidence source.
            var content = document.select("#csdata, #t_bio, #bio");
            if (content.isEmpty()) {
                throw QrzHttp.failure(HttpStatus.BAD_GATEWAY, "无法确认QRZ资料正文区域，请人工核对");
            }
            var result = extractor.extract("<html><body>" + content.outerHtml() + "</body></html>");
            var profile = profiles.extract(callsign, document);
            var controls = document.select("#csdata span[onmouseover]").stream()
                .filter(marker -> HOVER_PROMPT.matcher(marker.text()).matches()).toList();
            if (controls.isEmpty()) {
                return new QrzLookup(result, profile);
            }
            var control = controls.getFirst();
            if (credential.value != null && controls.size() == 1 && control.id().equals("qem")
                && control.attr("onmouseover").contains("showqem(")) {
                var decoded = QrzQmail.decode(html);
                if (decoded.isPresent()) {
                    return new QrzLookup(withProfileEmail(result, decoded.get()), profile);
                }
            }
            var notices = new ArrayList<>(result.notices());
            notices.add("QRZ 档案的 Email 字段需在登录后的网页中悬停查看。");
            return new QrzLookup(new QrzEmailCandidates(result.source(), result.candidates(), notices), profile);
        }).onErrorMap(QrzEmailParseException.class, error -> error.reason() == QrzEmailParseException.Reason.LOGIN_REQUIRED
            ? new QrzHttp.WebSessionExpired() : QrzHttp.parseFailure(error));
    }

    private static QrzEmailCandidates withProfileEmail(QrzEmailCandidates result, String address) {
        var candidates = new QrzEmailParsing();
        for (var candidate : result.candidates()) {
            for (var evidence : candidate.evidence()) {
                candidates.add(candidate.address(), evidence);
            }
        }
        candidates.add(address, new QrzEmailCandidates.Evidence(
            QrzEmailCandidates.Location.HTML_QRZ_QMAIL, "Email", address, "QRZ 登录后档案的 Email 字段"));
        return candidates.result(result.source(), result.notices());
    }

    private static boolean identifiesProfile(Document document, String callsign) {
        var profiles = document.select("#csdata");
        if (profiles.size() > 1) {
            return false;
        }
        var markers = profiles.select("span.hamcall");
        if (!markers.isEmpty()) {
            return markers.size() == 1 && markers.first().text().strip().equalsIgnoreCase(callsign);
        }
        var headings = document.select("h1");
        return headings.size() == 1 && identifiesHeading(headings.first(), callsign);
    }

    private static boolean reportsNoSearchResults(Document document, String callsign) {
        if (!document.title().equals("QRZ Callsign Database Search by QRZ Ham Radio")) {
            return false;
        }
        String message = "The search for \"" + callsign + "\" produced no results.";
        return document.select("#qrzcenter p").stream().anyMatch(paragraph -> paragraph.text().equalsIgnoreCase(message));
    }

    private static boolean identifiesHeading(Element heading, String callsign) {
        String text = heading.text().strip().toUpperCase(Locale.ROOT);
        String expected = callsign.toUpperCase(Locale.ROOT);
        return text.equals(expected) || text.startsWith(expected + " - ") || text.startsWith(expected + " ");
    }
}
