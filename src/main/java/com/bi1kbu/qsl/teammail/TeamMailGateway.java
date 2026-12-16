package com.bi1kbu.qsl.teammail;

import com.bi1kbu.qsl.eqsl.mail.EqslMailConfiguration;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public class TeamMailGateway {
    private final EqslMailConfiguration configurations;
    private final EqslSmtpSender sender;
    @Autowired
    public TeamMailGateway(ReactiveExtensionClient client) {
        this(new EqslMailConfiguration(client), new EqslSmtpSender());
    }
    TeamMailGateway(EqslMailConfiguration configurations, EqslSmtpSender sender) {
        this.configurations = configurations; this.sender = sender;
    }
    public Mono<Prepared> prepare() {
        return configurations.load().map(configuration -> new Prepared(configuration, sender));
    }
    public static class Prepared {
        private final EqslMailConfiguration.Configuration configuration;
        private final EqslSmtpSender sender;
        Prepared(EqslMailConfiguration.Configuration configuration, EqslSmtpSender sender) {
            this.configuration = configuration; this.sender = sender;
        }
        public String senderAddress() { return configuration.senderAddress(); }
        public String senderName() { return configuration.displayName(); }
        public Mono<EqslSmtpSender.Result> send(TeamMailMessage.Spec message) {
            return Mono.fromCallable(() -> sender.sendText(configuration,
                    new EqslSmtpSender.PlainTextDelivery(message.recipient(), message.subject(), message.body())))
                .subscribeOn(Schedulers.boundedElastic());
        }
        @Override public String toString() { return "TeamMailPrepared[redacted]"; }
    }
}
