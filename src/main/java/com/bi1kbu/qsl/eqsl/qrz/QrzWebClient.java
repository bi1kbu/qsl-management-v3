package com.bi1kbu.qsl.eqsl.qrz;

import java.util.Locale;
import org.jsoup.nodes.Element;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import reactor.core.publisher.Mono;

@Component
public class QrzWebClient {
    private final QrzHttp http;
    private final QrzHtmlEmailExtractor extractor = new QrzHtmlEmailExtractor();

    public QrzWebClient() { http = new QrzHttp(); }
    QrzWebClient(ExchangeFunction exchange) { http = new QrzHttp(exchange); }

    Mono<QrzEmailCandidates> lookup(String callsign, QrzCredentials.Credential credential) {
        return http.html(callsign, credential.value).map(html -> {
            // Let the bounded parser reject login/challenge pages before considering identity.
            var document = QrzHtmlEmailExtractor.checkedDocument(html);
            var headings = document.select("h1");
            boolean identified = headings.size() == 1 && identifies(headings.first(), callsign);
            if (!identified) {
                throw QrzHttp.failure(HttpStatus.BAD_GATEWAY, "无法确认QRZ页面主体呼号，请改用官方XML或人工核对");
            }
            // A profile's introduction, not navigation/footer links, is the evidence source.
            var content = document.select("#csdata, #t_bio, #bio");
            if (content.isEmpty()) {
                throw QrzHttp.failure(HttpStatus.BAD_GATEWAY, "无法确认QRZ资料正文区域，请人工核对");
            }
            return extractor.extract("<html><body>" + content.outerHtml() + "</body></html>");
        }).onErrorMap(QrzEmailParseException.class, QrzHttp::parseFailure);
    }

    private static boolean identifies(Element heading, String callsign) {
        String text = heading.text().strip().toUpperCase(Locale.ROOT);
        String expected = callsign.toUpperCase(Locale.ROOT);
        return text.equals(expected) || text.startsWith(expected + " - ") || text.startsWith(expected + " ");
    }
}
