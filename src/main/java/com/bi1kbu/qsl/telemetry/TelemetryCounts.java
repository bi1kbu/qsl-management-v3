package com.bi1kbu.qsl.telemetry;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.qso.Qso;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.plugin.PluginContext;

/** Each retained object contributes once; deleted and voided are overlapping subsets. */
@Component
public class TelemetryCounts {
    private final ReactiveExtensionClient client;
    private final Clock clock;
    private final String pluginVersion;

    @Autowired
    public TelemetryCounts(ReactiveExtensionClient client, PluginContext context) {
        this(client, Clock.systemUTC(), context.getVersion());
    }
    TelemetryCounts(ReactiveExtensionClient client, Clock clock, String pluginVersion) {
        this.client = client; this.clock = clock; this.pluginVersion = pluginVersion;
    }

    public Mono<TelemetryModels.Preview> collect(String siteUrl) {
        return Mono.defer(() -> {
            var started = clock.instant();
            var options = ListOptions.builder().build();
            var qsos = client.listAll(Qso.class, options, Sort.unsorted())
                .reduce(new long[2], (count, qso) -> {
                    count[0] = Math.incrementExact(count[0]);
                    if (qso.getDeleted()) { count[1] = Math.incrementExact(count[1]); }
                    return count;
                });
            var cards = client.listAll(Card.class, options, Sort.unsorted())
                .reduce(new long[3], (count, card) -> {
                    if (card.getSpec() == null) { throw new IllegalStateException("纸卡缺少状态，无法统计"); }
                    count[0] = Math.incrementExact(count[0]);
                    if (card.getSpec().deleted()) { count[1] = Math.incrementExact(count[1]); }
                    if (card.voided()) { count[2] = Math.incrementExact(count[2]); }
                    return count;
                });
            var eqsl = client.listAll(EqslCard.class, options, Sort.unsorted())
                .reduce(new long[2], (count, card) -> {
                    count[0] = Math.incrementExact(count[0]);
                    if (card.getVoided()) { count[1] = Math.incrementExact(count[1]); }
                    return count;
                });
            return Mono.zip(qsos, cards, eqsl).map(values -> new TelemetryModels.Preview(siteUrl,
                started, clock.instant(), new TelemetryModels.Counts(values.getT1()[0], values.getT1()[1],
                    values.getT2()[0], values.getT2()[1], values.getT2()[2], values.getT3()[0], values.getT3()[1]), pluginVersion));
        });
    }
}
