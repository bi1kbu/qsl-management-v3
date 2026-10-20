package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads Parcel-owned membership and durable return locks without calling a service. */
public final class ParcelCardRelations {
    private final ReactiveExtensionClient client;

    public ParcelCardRelations(ReactiveExtensionClient client) { this.client = client; }

    public Mono<Relation> forCard(String callsignId, String cardId) {
        return client.listAll(Parcel.class, ListOptions.builder()
                .andQuery(equal("relatedCardIds", cardId)).build(), Sort.by("metadata.name"))
            .take(2).collectList().map(items -> {
                if (items.size() > 1 || (!items.isEmpty()
                    && !callsignId.equals(items.getFirst().getSpec().callsignId()))) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "卡片包裹关系异常，请人工核对");
                }
                if (items.isEmpty()) { return new Relation(null, false, false); }
                var parcel = items.getFirst();
                return new Relation(parcel.getMetadata().getName(), parcel.returnPending(),
                    parcel.getSpec().dispatch() != null);
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "卡片包裹关系索引不可用，无法核对允许动作", error));
    }

    public record Relation(String parcelId, boolean returnPending, boolean dispatched) {
        public void requireNoReturn() {
            if (returnPending) { throw conflict("卡片退回尚未完成，请先继续原包裹退回任务"); }
        }
        public void requireUnpacked() {
            requireNoReturn();
            if (parcelId != null) { throw conflict(dispatched ? "卡片已经投递，不能退回或释放"
                : "卡片仍在包裹中，请先从原包裹退回制卡"); }
        }
        private static ResponseStatusException conflict(String message) {
            return new ResponseStatusException(HttpStatus.CONFLICT, message);
        }
    }
}
