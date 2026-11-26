package com.bi1kbu.qsl.eqsl.qrz;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.w3c.dom.Element;
import reactor.core.publisher.Mono;

@Component
public class QrzXmlClient {
    private final QrzHttp http;
    private final QrzXmlEmailParser parser = new QrzXmlEmailParser();
    private final ConcurrentHashMap<String, Mono<String>> keys = new ConcurrentHashMap<>();

    public QrzXmlClient() { http = new QrzHttp(); }
    QrzXmlClient(ExchangeFunction exchange) { http = new QrzHttp(exchange); }

    Mono<QrzEmailCandidates> lookup(String callsign, QrzCredentials.Credential credential) {
        return lookupOnce(callsign, credential, false).onErrorMap(QrzEmailParseException.class, QrzHttp::parseFailure);
    }

    void forget(String reference) { if (reference != null) { keys.remove(reference); } }

    private Mono<QrzEmailCandidates> lookupOnce(String callsign, QrzCredentials.Credential credential, boolean retried) {
        return Mono.defer(() -> {
            Mono<String> active = key(credential);
            return active.flatMap(key -> {
            var form = new LinkedMultiValueMap<String, String>();
            form.add("s", key); form.add("callsign", callsign);
            return http.xml(form).flatMap(xml -> {
                var session = QrzXmlEmailParser.session(xml);
                if ("session timeout".equalsIgnoreCase(QrzXmlEmailParser.text(
                    QrzXmlEmailParser.single(session, "Error", false)).strip()) && !retried) {
                    keys.remove(credential.reference, active);
                    return lookupOnce(callsign, credential, true);
                }
                QrzXmlEmailParser.checkSession(session);
                String refreshed = QrzXmlEmailParser.text(QrzXmlEmailParser.single(session, "Key", true)).strip();
                keys.replace(credential.reference, active, Mono.just(refreshed));
                return Mono.just(parser.parse(callsign, xml));
            });
            });
        });
    }

    private Mono<String> key(QrzCredentials.Credential credential) {
        return keys.computeIfAbsent(credential.reference, reference -> Mono.defer(() -> {
            var form = new LinkedMultiValueMap<String, String>();
            form.add("username", credential.username); form.add("password", credential.value);
            form.add("agent", "QSL-Management/3.0");
            return http.xml(form).map(xml -> {
                Element session = QrzXmlEmailParser.session(xml);
                QrzXmlEmailParser.checkSession(session);
                return QrzXmlEmailParser.text(QrzXmlEmailParser.single(session, "Key", true)).strip();
            });
        }).doOnError(error -> keys.remove(reference)).cache());
    }
}
