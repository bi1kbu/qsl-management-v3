package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import java.util.List;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads immutable shipment predecessors; a receipt never substitutes for physical custody. */
final class ParcelResending {
    private final ReactiveExtensionClient client;

    ParcelResending(ReactiveExtensionClient client) { this.client = client; }

    Mono<List<Parcel>> history(String scope, String cardId) {
        return client.listAll(Parcel.class, ListOptions.builder().andQuery(equal("allCardIds", cardId)).build(),
                Sort.by(Sort.Order.desc("metadata.creationTimestamp"), Sort.Order.asc("metadata.name")))
            .collectList().doOnNext(items -> {
                if (items.stream().anyMatch(parcel -> !scope.equals(parcel.cardScope(cardId)))) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "卡片寄送历史归属异常，请人工核对");
                }
            });
    }

    Mono<List<Parcel.ResendOrigin>> origins(List<Parcel.ConfirmationGroup> groups) {
        return Flux.fromIterable(groups).concatMap(group -> Flux.fromIterable(group.cardIds())
            .concatMap(id -> history(group.callsignId(), id).flatMap(items -> origin(items, id))))
            .collectList();
    }

    static Mono<Parcel.ResendOrigin> origin(List<Parcel> history, String cardId) {
        var dispatched = history.stream().filter(parcel -> parcel.getSpec().dispatch() != null
            && parcel.getSpec().currentCardIds().contains(cardId)).toList();
        if (dispatched.isEmpty()) { return Mono.empty(); }
        // Follow actual predecessor links, not wall-clock ordering (a server clock may be adjusted).
        var latest = dispatched.stream().filter(parcel -> dispatched.stream().noneMatch(next ->
            next.getResendOrigins().stream().anyMatch(source -> source.cardId().equals(cardId)
                && source.parcelId().equals(parcel.getMetadata().getName())))).toList();
        if (latest.size() != 1) {
            return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "原卡寄送链存在矛盾，请人工核对"));
        }
        var previous = latest.getFirst();
        var recall = previous.activeRecall(cardId);
        if (recall == null) { return Mono.error(ParcelPacking.conflict("原卡须先登记已经实际取回，才能再次入包")); }
        return Mono.just(new Parcel.ResendOrigin(cardId, previous.getMetadata().getName(), recall.requestId()));
    }

    static boolean repacked(List<Parcel> history, String parcelId, String recallId) {
        return history.stream().flatMap(parcel -> parcel.getResendOrigins().stream())
            .anyMatch(source -> source.parcelId().equals(parcelId) && source.recallId().equals(recallId));
    }
}
