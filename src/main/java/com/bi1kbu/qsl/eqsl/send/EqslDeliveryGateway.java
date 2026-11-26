package com.bi1kbu.qsl.eqsl.send;

import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import reactor.core.publisher.Mono;

/** The sole SMTP boundary. Tests supply a local in-memory implementation. */
public interface EqslDeliveryGateway {
    Mono<Prepared> prepare();
    interface Prepared {
        String senderAddress();
        String senderDisplayName();
        Mono<EqslSmtpSender.Result> send(EqslSmtpSender.Delivery delivery);
    }
}
