package com.bi1kbu.qsl.application;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.TableOrder;
import com.bi1kbu.qsl.callsign.CallsignInstance;
import com.bi1kbu.qsl.callsign.CallsignOperations;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.card.CardQuery.Delivery;
import com.bi1kbu.qsl.card.ReceivedCardLinks;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.qso.Qso;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** Public, instance-scoped projections of QSO and physical card facts. */
@Component
public class PublicCardQueryService {
    private static final Sort QSO_ORDER = TableOrder.by("occurredAt", Sort.Direction.DESC);
    private static final Sort CARD_ORDER = TableOrder.by("recordCreatedAt", Sort.Direction.DESC);
    private static final List<String> RECEIVED_CARD_KINDS = List.of("QSL", "EYEBALL");
    private final ReactiveExtensionClient client;
    private final ApplicationOperations applications;
    private final ApplicationSiteSettingsService site;
    private final ApplicationSettingsService settings;
    private final CallsignOperations callsigns;
    private final QsoOperations qsos;
    private final ReceivedOperations received;
    private final ParcelCardRelations parcels;

    public PublicCardQueryService(ReactiveExtensionClient client, ApplicationOperations applications,
                                  ApplicationSiteSettingsService site, ApplicationSettingsService settings,
                                  CallsignOperations callsigns, QsoOperations qsos, ReceivedOperations received) {
        this.client = client;
        this.applications = applications;
        this.site = site;
        this.settings = settings;
        this.callsigns = callsigns;
        this.qsos = qsos;
        this.received = received;
        this.parcels = new ParcelCardRelations(client);
    }

    public record Entry(String callsignId, String call, Summary summary) { }

    public record Summary(long cardTotal, long qsoTotal, long eyeballTotal, long sentTotal,
                          long pendingSendTotal, long deliverySignedTotal, long receivedTotal) { }

    public record Records(String call, Page<QsoItem> qsos, Page<CardItem> cards) { }

    public record Page<T>(List<T> items, int page, int size, long total) { }

    public record QsoItem(PublicQsoFields fields) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record CardItem(String id, Card.Type type, String createdDate, Boolean sent, Boolean received,
                           Boolean receiptConfirmed, Delivery delivery) { }

    public Mono<Entry> entry(String callsignId) {
        return applications.run(() -> callsigns.run(() -> {
            String requested = InputText.optional(callsignId, "呼号实例编号", 128);
            return site.resolveWithinOperation(requested)
                .switchIfEmpty(Mono.error(notOpen()))
                .onErrorMap(ResponseStatusException.class, error ->
                    error.getStatusCode().value() == 404 ? notOpen() : error)
                .flatMap(scope -> open(scope).flatMap(instance -> summary(scope)
                    .map(summary -> new Entry(scope, instance.getSpec().callsign(), summary))));
        }));
    }

    public Mono<Records> records(String callsignId, String otherCall, int qsoPage, int cardPage, int size) {
        return applications.run(() -> callsigns.run(() -> {
            String scope = InputText.required(callsignId, "呼号实例编号", 128);
            String call = CallsignSubject.suggestion(InputText.required(otherCall, "对方呼号", 64));
            if (call == null) { throw InputText.invalid("请输入对方呼号，例如 BG4TEST"); }
            if (qsoPage < 1 || cardPage < 1 || size < 1 || size > 100) {
                throw InputText.invalid("页码须大于 0，每页条数须为 1–100");
            }
            return open(scope).flatMap(instance -> Mono.zip(qsoPage(scope, call, qsoPage, size),
                cardPage(scope, call, cardPage, size), (logs, cards) -> new Records(call, logs, cards)));
        }));
    }

    private Mono<CallsignInstance> open(String scope) {
        return settings.requireQueryOpenWithinOperation(scope).switchIfEmpty(Mono.error(notOpen()))
            .doOnNext(instance -> {
                if (!scope.equals(instance.getMetadata().getName())) { throw unavailable(); }
            });
    }

    private Mono<Summary> summary(String scope) {
        var qsoTotal = qsos.run(() -> client.countBy(Qso.class, qsoOptions(scope).build())
            .switchIfEmpty(Mono.error(unavailable())));
        var receivedTotal = received.run(() -> client.countBy(ReceivedItem.class, receivedOptions(scope).build())
            .switchIfEmpty(Mono.error(unavailable())));
        var cards = parcels.deliveries(scope).flatMap(deliveries ->
            client.listAll(Card.class, cardOptions(scope).build(), Sort.unsorted())
                .collect(CardTotals::new, (totals, card) -> {
                    requireCard(card, scope);
                    totals.add(card, delivery(card, deliveries));
                }));
        return Mono.zip(cards, qsoTotal, receivedTotal).map(results -> {
            var totals = results.getT1();
            return new Summary(totals.cards, results.getT2(), totals.eyeball, totals.sent, totals.pending,
                totals.signed, results.getT3());
        });
    }

    private Mono<Page<QsoItem>> qsoPage(String scope, String call, int page, int size) {
        var options = qsoOptions(scope).andQuery(equal("callSubject", call)).build();
        return qsos.run(() -> client.listBy(Qso.class, options, PageRequestImpl.of(page, size, QSO_ORDER))
            .switchIfEmpty(Mono.error(unavailable()))
            .map(result -> {
                var ids = new HashSet<String>();
                var items = result.getItems().stream().map(qso -> {
                    if (!scope.equals(qso.getSpec().callsignId()) || qso.getDeleted()
                        || !call.equals(CallsignSubject.recorded(qso.getSpec().fields()))
                        || qso.getMetadata().getDeletionTimestamp() != null || !ids.add(qso.getMetadata().getName())) {
                        throw unavailable();
                    }
                    return new QsoItem(PublicQsoFields.from(qso.getSpec().fields()));
                }).toList();
                return new Page<>(items, page, size, result.getTotal());
            }));
    }

    private Mono<Page<CardItem>> cardPage(String scope, String call, int page, int size) {
        var options = cardOptions(scope).andQuery(equal("snapshotCallSubjects", call)).build();
        return client.listBy(Card.class, options, PageRequestImpl.of(page, size, CARD_ORDER))
            .switchIfEmpty(Mono.error(unavailable()))
            .flatMap(result -> {
                var cards = result.getItems();
                var ids = new HashSet<String>();
                for (var card : cards) {
                    requireCard(card, scope);
                    if (!card.counterpartSubjects().contains(call) || !ids.add(card.getMetadata().getName())) {
                        throw unavailable();
                    }
                }
                var receivedIds = cards.stream().flatMap(card -> card.currentReceivedIds().stream())
                    .collect(Collectors.toSet());
                return Mono.zip(parcels.deliveries(scope, ids), receivedFacts(scope, receivedIds),
                    (deliveries, receipts) -> new Page<>(cards.stream().map(card -> cardItem(card, call, deliveries, receipts))
                        .toList(), page, size, result.getTotal()));
            });
    }

    private Mono<Map<String, ReceivedFact>> receivedFacts(String scope, Set<String> ids) {
        if (ids.isEmpty()) { return Mono.just(Map.of()); }
        var options = receivedOptions(scope).andQuery(in("metadata.name", ids.stream().sorted().toList())).build();
        return received.run(() -> client.listAll(ReceivedItem.class, options, Sort.unsorted())
            .collect(HashMap<String, ReceivedFact>::new, (facts, item) -> {
                var spec = item.getSpec();
                var id = item.getMetadata().getName();
                if (!scope.equals(spec.callsignId()) || item.isSoftDeleted() || !ids.contains(id)
                    || item.getMetadata().getDeletionTimestamp() != null || spec.fields().kind() == ReceivedItem.Kind.OTHER) {
                    throw unavailable();
                }
                String rawCall = spec.fields().call();
                var fact = new ReceivedFact(item.callSubject(), ReceivedCardLinks.key(rawCall),
                    item.getPendingAudit() == null && item.pendingMove() == null);
                if (facts.putIfAbsent(id, fact) != null) { throw unavailable(); }
            }).map(Map::copyOf));
    }

    private record ReceivedFact(String subject, String call, boolean confirmed) { }

    private static CardItem cardItem(Card card, String subject, Map<String, Delivery> deliveries,
                                     Map<String, ReceivedFact> receipts) {
        var spec = card.getSpec();
        var delivery = delivery(card, deliveries);
        var date = spec.createdAt() == null ? null : LocalDate.ofInstant(spec.createdAt(), ZoneOffset.UTC).toString();
        Boolean sent = sent(delivery);
        return new CardItem(card.getMetadata().getName(), card.type(), date, sent, received(card, subject, receipts),
            sent == null ? null : delivery == Delivery.RECEIVED, delivery);
    }

    private static Boolean sent(Delivery delivery) {
        return switch (delivery) {
            case DISPATCHED, RECEIVED, HANDED_OVER -> true;
            case UNPACKED, AWAITING_DISPATCH, WAITING_RESEND, OFFLINE_PENDING -> false;
            case OPERATION_PENDING, OFFLINE_UNKNOWN -> null;
            case VOIDED -> throw unavailable();
        };
    }

    private static Boolean received(Card card, String subject, Map<String, ReceivedFact> facts) {
        if (card.getPendingAudit() != null) { return null; }
        boolean pending = false;
        for (String id : card.currentReceivedIds()) {
            var fact = facts.get(id);
            if (fact == null || !matchesReceivedSubject(card, subject, fact)) { continue; }
            if (fact.confirmed()) { return true; }
            pending = true;
        }
        return pending ? null : Boolean.FALSE;
    }

    private static boolean matchesReceivedSubject(Card card, String subject, ReceivedFact fact) {
        if (fact.subject() != null) { return subject.equals(fact.subject()); }
        if (fact.call() == null) { return false; }
        // An exact call on this snapshot can resolve this existing association without inferring the subject globally.
        if (card.getEyeball() != null) {
            var fields = card.getEyeball().fields();
            return fields != null && subject.equals(fields.callSubject())
                && fact.call().equals(ReceivedCardLinks.key(fields.call()));
        }
        return card.getSpec().qsoSnapshots().stream().map(Card.QsoSnapshot::fields).filter(Objects::nonNull)
            .anyMatch(fields -> subject.equals(fields.callSubject()) && fact.call().equals(ReceivedCardLinks.key(fields.call())));
    }

    private static Delivery delivery(Card card, Map<String, Delivery> deliveries) {
        return card.getPendingAudit() != null ? Delivery.OPERATION_PENDING
            : CardDelivery.current(card, deliveries.get(card.getMetadata().getName()));
    }

    private static void requireCard(Card card, String scope) {
        var spec = card.getSpec();
        if (!scope.equals(spec.callsignId()) || spec.deleted() || spec.released() || card.voided()
            || card.getMetadata().getDeletionTimestamp() != null) { throw unavailable(); }
    }

    private static ListOptions.ListOptionsBuilder qsoOptions(String scope) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", scope)).andQuery(equal("deleted", "false"));
    }

    private static ListOptions.ListOptionsBuilder cardOptions(String scope) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(equal("spec.deleted", "false")).andQuery(equal("spec.released", "false"))
            .andQuery(equal("voided", "false"));
    }

    private static ListOptions.ListOptionsBuilder receivedOptions(String scope) {
        return ListOptions.builder().andQuery(equal("spec.callsignId", scope)).andQuery(equal("softDeleted", "false"))
            .andQuery(in("spec.fields.kind", RECEIVED_CARD_KINDS));
    }

    private static ResponseStatusException notOpen() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "此呼号暂未开放卡片查询");
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取卡片查询资料");
    }

    private static class CardTotals {
        private long cards;
        private long eyeball;
        private long sent;
        private long pending;
        private long signed;

        private void add(Card card, Delivery delivery) {
            cards++;
            if (card.type() != Card.Type.QSL) { eyeball++; }
            var sentState = sent(delivery);
            if (Boolean.TRUE.equals(sentState)) { sent++; }
            if (Boolean.FALSE.equals(sentState)) { pending++; }
            if (delivery == Delivery.RECEIVED) { signed++; }
        }
    }
}
