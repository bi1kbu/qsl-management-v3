package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.eqsl.mail.EqslMailConfiguration;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ReactiveExtensionClient;

@Component
public final class EqslSmtpGateway implements EqslDeliveryGateway {
    private final EqslMailConfiguration configurations;
    private final EqslSmtpSender sender = new EqslSmtpSender();
    public EqslSmtpGateway(ReactiveExtensionClient client) { configurations = new EqslMailConfiguration(client); }
    @Override public Mono<Prepared> prepare() {
        return configurations.load().map(configuration -> new Prepared() {
            @Override public String senderAddress() { return configuration.senderAddress(); }
            @Override public String senderDisplayName() { return configuration.displayName(); }
            @Override public Mono<EqslSmtpSender.Result> send(EqslSmtpSender.Delivery delivery) {
                return Mono.fromCallable(() -> sender.send(configuration, delivery)).subscribeOn(Schedulers.boundedElastic());
            }
            @Override public String toString() { return "EqslPreparedSender[redacted]"; }
        });
    }
}
