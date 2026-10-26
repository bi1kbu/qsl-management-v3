package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.card.CardQuery;
import java.util.HashMap;
import java.util.Map;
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

    /** Reads all Parcel facts for one instance once; receipt belongs to the card's group. */
    public Mono<Map<String, CardQuery.Delivery>> deliveries(String callsignId) {
        return client.listAll(Parcel.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", callsignId)).build(), Sort.unsorted())
            .collectList().map(items -> {
                var deliveries = new HashMap<String, CardQuery.Delivery>();
                var owners = new HashMap<String, String>();
                for (var parcel : items) {
                    if (parcel.getSpec() == null || parcel.getSpec().groups() == null
                        || parcel.getSpec().groups().isEmpty()
                        || !callsignId.equals(parcel.getSpec().callsignId())) {
                        throw unavailable("包裹实例归属异常，请人工核对");
                    }
                    String parcelId = parcel.getMetadata().getName();
                    for (var group : parcel.getSpec().groups()) {
                        if (!callsignId.equals(group.callsignId()) || group.cardIds() == null) {
                            throw unavailable("包裹确认组归属异常，请人工核对");
                        }
                        var delivery = group.receipt() != null ? CardQuery.Delivery.RECEIVED
                            : parcel.getSpec().dispatch() != null ? CardQuery.Delivery.DISPATCHED
                            : CardQuery.Delivery.AWAITING_DISPATCH;
                        for (String cardId : group.cardIds()) {
                            putOwner(owners, cardId, parcelId);
                            deliveries.put(cardId, delivery);
                        }
                    }
                    if (parcel.returnPending()) {
                        String cardId = parcel.getReturnTask().cardId();
                        if (cardId == null || cardId.isBlank()
                            || (owners.putIfAbsent(cardId, parcelId) != null
                                && !parcelId.equals(owners.get(cardId)))) {
                            throw unavailable("卡片包裹关系异常，请人工核对");
                        }
                        deliveries.put(cardId, CardQuery.Delivery.RETURN_PENDING);
                    }
                }
                return Map.copyOf(deliveries);
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : unavailable("卡片包裹关系索引不可用，无法查询寄送状态", error));
    }

    private static void putOwner(Map<String, String> owners, String cardId, String parcelId) {
        if (cardId == null || cardId.isBlank() || owners.putIfAbsent(cardId, parcelId) != null) {
            throw unavailable("卡片包裹关系异常，请人工核对");
        }
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }

    private static ResponseStatusException unavailable(String message, Throwable cause) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message, cause);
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
