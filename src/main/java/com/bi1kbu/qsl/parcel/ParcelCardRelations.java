package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.card.CardQuery;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Reads Parcel-owned membership, receipt facts and pending movement locks. */
public final class ParcelCardRelations {
    private final ReactiveExtensionClient client;

    public ParcelCardRelations(ReactiveExtensionClient client) { this.client = client; }

    /** Each retained dispatched parcel contributes one fact per card, including later recalls and resends. */
    public Mono<List<DispatchFact>> dispatches(String callsignId) {
        return client.listAll(Parcel.class, ListOptions.builder().andQuery(equal("callsignIds", callsignId)).build(),
                Sort.unsorted()).collectList().map(items -> {
                var facts = new ArrayList<DispatchFact>();
                var parcelIds = new HashSet<String>();
                for (var parcel : items) {
                    String parcelId = parcel.getMetadata().getName();
                    if (!parcel.callsignIds().contains(callsignId) || !parcelIds.add(parcelId)
                        || parcel.getMetadata().getDeletionTimestamp() != null) {
                        throw unavailable("包裹统计归属或记录异常，请人工核对");
                    }
                    if (parcel.getSpec().dispatch() == null) { continue; }
                    if (parcel.auditPending()) {
                        throw unavailable("包裹尚有审计待完成，补记后再读取收发趋势");
                    }
                    var members = new HashSet<String>();
                    for (var group : parcel.getSpec().groups()) {
                        for (String cardId : group.cardIds()) {
                            if (!members.add(cardId)) { throw unavailable("卡片在同一包裹中重复归组，请人工核对"); }
                            if (callsignId.equals(group.callsignId())) {
                                facts.add(new DispatchFact(parcelId, cardId, parcel.getSpec().dispatch().at()));
                            }
                        }
                    }
                }
                return List.copyOf(facts);
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : unavailable("包裹投递历史暂不可用，无法统计收发趋势", error));
    }

    public record DispatchFact(String parcelId, String cardId, Instant at) { }

    public Mono<Relation> forCard(String callsignId, String cardId) {
        return client.listAll(Parcel.class, ListOptions.builder()
                .andQuery(equal("relatedCardIds", cardId)).build(), Sort.by("metadata.name"))
            .take(2).collectList().map(items -> {
                if (items.size() > 1 || (!items.isEmpty()
                    && !callsignId.equals(scopeOf(items.getFirst(), cardId)))) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "卡片包裹关系异常，请人工核对");
                }
                if (items.isEmpty()) { return new Relation(null, false, false, false); }
                var parcel = items.getFirst();
                return new Relation(parcel.getMetadata().getName(), parcel.auditPending(),
                    parcel.getSpec().dispatch() != null, parcel.getSpec().groups().stream()
                        .anyMatch(group -> group.cardIds().contains(cardId) && group.receipt() != null));
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "卡片包裹关系索引不可用，无法核对允许动作", error));
    }

    /** Reads all Parcel facts for one instance once; receipt belongs to the card's group. */
    public Mono<Map<String, CardQuery.Delivery>> deliveries(String callsignId) {
        return deliveries(callsignId, ListOptions.builder().andQuery(equal("callsignIds", callsignId)).build(),
            cardId -> true);
    }

    /** Limits a paginated read to parcels that have held one of the requested cards. */
    public Mono<Map<String, CardQuery.Delivery>> deliveries(String callsignId, Set<String> cardIds) {
        if (cardIds.isEmpty()) { return Mono.just(Map.of()); }
        var options = ListOptions.builder().andQuery(equal("callsignIds", callsignId))
            .andQuery(in("allCardIds", cardIds.stream().sorted().toList())).build();
        return deliveries(callsignId, options, cardIds::contains);
    }

    private Mono<Map<String, CardQuery.Delivery>> deliveries(String callsignId, ListOptions options,
                                                             Predicate<String> includesCard) {
        return client.listAll(Parcel.class, options, Sort.unsorted())
            .collectList().map(items -> {
                var deliveries = new HashMap<String, CardQuery.Delivery>();
                var owners = new HashMap<String, String>();
                var recalled = new HashSet<String>();
                for (var parcel : items) {
                    if (!parcel.callsignIds().contains(callsignId)) { throw unavailable("包裹实例归属异常，请人工核对"); }
                    parcel.getRecalls().stream().filter(recall -> includesCard.test(recall.cardId()) && recall.cancellation() == null
                        && callsignId.equals(parcel.cardScope(recall.cardId()))).forEach(recall -> recalled.add(recall.cardId()));
                    for (String cardId : parcel.relatedCardIds()) {
                        if (!includesCard.test(cardId) || !callsignId.equals(parcel.cardScope(cardId))) { continue; }
                        putOwner(owners, cardId, parcel.getMetadata().getName());
                        if (parcel.getSpec().groups().stream().filter(value -> value.cardIds().contains(cardId)).count() > 1) {
                            throw unavailable("卡片在同一包裹中重复归组，请人工核对");
                        }
                        var group = parcel.getSpec().groups().stream().filter(value -> value.cardIds().contains(cardId)).findFirst();
                        var delivery = parcel.auditPending() ? CardQuery.Delivery.OPERATION_PENDING
                            : group.orElseThrow().receipt() != null ? CardQuery.Delivery.RECEIVED
                            : parcel.getSpec().dispatch() != null ? CardQuery.Delivery.DISPATCHED
                            : CardQuery.Delivery.AWAITING_DISPATCH;
                        deliveries.put(cardId, delivery);
                    }
                }
                recalled.forEach(id -> deliveries.putIfAbsent(id, CardQuery.Delivery.WAITING_RESEND));
                return Map.copyOf(deliveries);
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : unavailable("卡片包裹关系索引不可用，无法查询寄送状态", error));
    }

    /** Includes cards later removed from a parcel; physical custody history cannot be undone. */
    public Mono<Boolean> wasEverPacked(String callsignId, String cardId) {
        return client.listAll(Parcel.class, ListOptions.builder()
                .andQuery(equal("allCardIds", cardId)).build(), Sort.unsorted())
            .collectList().map(items -> {
                if (items.stream().anyMatch(parcel -> !callsignId.equals(scopeOf(parcel, cardId)))) {
                    throw unavailable("卡片寄送历史归属异常，请人工核对");
                }
                return !items.isEmpty();
            }).onErrorMap(error -> error instanceof ResponseStatusException ? error
                : unavailable("卡片寄送历史索引不可用，无法核对取回登记", error));
    }

    private static String scopeOf(Parcel parcel, String cardId) { return parcel.cardScope(cardId); }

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

    public record Relation(String parcelId, boolean operationPending, boolean dispatched, boolean receiptConfirmed) {
        public void requireReady() {
            if (operationPending) { throw conflict("所在包裹尚有审计待完成，请先补记"); }
        }
        public void requireVoidable() {
            requireReady();
            if (parcelId != null && !(dispatched && receiptConfirmed)) {
                throw conflict(dispatched ? "尚未确认收到；须先登记实际取回后再作废"
                    : "卡片仍在待投递包裹中，请先移出待寄");
            }
        }
        public void requireUnpacked() {
            requireReady();
            if (parcelId != null) { throw conflict(dispatched ? "卡片已经投递；实际取回原卡后才能办理后续"
                : "卡片仍在包裹中，请先移出待寄"); }
        }
        private static ResponseStatusException conflict(String message) {
            return new ResponseStatusException(HttpStatus.CONFLICT, message);
        }
    }
}
