package com.bi1kbu.qsl.audit;

import static run.halo.app.extension.index.query.QueryFactory.equal;

import java.time.LocalDate;
import java.util.List;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Test-only reads include both legacy day documents and rolling shards. */
public final class AuditProbeSupport {
    private AuditProbeSupport() { }

    public static Flux<DailyAudit> shards(ReactiveExtensionClient client, LocalDate date) {
        var options = ListOptions.builder().andQuery(equal("spec.date", date.toString())).build();
        return client.listAllNames(DailyAudit.class, options, Sort.by("metadata.name"))
            .concatMap(name -> client.fetch(DailyAudit.class, name), 1);
    }

    public static Mono<List<AuditEvent>> entries(ReactiveExtensionClient client, LocalDate date) {
        return shards(client, date).concatMap(day -> Flux.fromIterable(day.getSpec().entries())).collectList();
    }
}
