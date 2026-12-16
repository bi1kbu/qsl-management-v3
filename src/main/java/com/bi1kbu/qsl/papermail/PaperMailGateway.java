package com.bi1kbu.qsl.papermail;

import com.bi1kbu.qsl.eqsl.mail.EqslMailConfiguration;
import com.bi1kbu.qsl.eqsl.mail.EqslSmtpSender;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads Halo's SMTP settings but performs exactly one explicit transport attempt, without Halo retries. */
@Component
public class PaperMailGateway {
    private final EqslMailConfiguration configurations;
    private final EqslSmtpSender sender;

    @Autowired
    public PaperMailGateway(ReactiveExtensionClient client) {
        this(new EqslMailConfiguration(client), new EqslSmtpSender());
    }
    PaperMailGateway(EqslMailConfiguration configurations, EqslSmtpSender sender) {
        this.configurations = configurations; this.sender = sender;
    }

    /** Must finish before the durable STARTED marker is written. */
    public Mono<Prepared> prepare() {
        return configurations.load().map(configuration -> new Prepared(configuration, sender));
    }

    /** Opaque per-attempt settings; credentials never enter a notice or HTTP response. */
    public static final class Prepared {
        private final EqslMailConfiguration.Configuration configuration;
        private final EqslSmtpSender sender;
        private Prepared(EqslMailConfiguration.Configuration configuration, EqslSmtpSender sender) {
            this.configuration = configuration; this.sender = sender;
        }
        public Mono<EqslSmtpSender.Result> send(PaperMailNotice notice) {
            var spec = notice.getSpec();
            return Mono.fromCallable(() -> sender.sendText(configuration,
                    new EqslSmtpSender.PlainTextDelivery(spec.event().email(), spec.subject(), spec.body())))
                .subscribeOn(Schedulers.boundedElastic());
        }
        @Override public String toString() { return "PaperMailPrepared[redacted]"; }
    }
}
