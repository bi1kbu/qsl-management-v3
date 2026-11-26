package com.bi1kbu.qsl.eqsl.send;

import static run.halo.app.extension.index.query.Queries.equal;

import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Internal query contract; callers own current card/instance authorization. */
@Component
public class EqslSendHistory {
    private final ReactiveExtensionClient client;
    public EqslSendHistory(ReactiveExtensionClient client) { this.client = client; }
    public Flux<EqslSendAttempt> forCard(String scope, String cardId) {
        return client.listAll(EqslSendAttempt.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", scope)).andQuery(equal("spec.cardId", cardId)).build(),
                Sort.by(Sort.Order.asc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")))
            .filter(attempt -> scope.equals(attempt.getSpec().callsignId()) && cardId.equals(attempt.getSpec().cardId()));
    }
}
