package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;
import static run.halo.app.extension.index.query.Queries.contains;
import static run.halo.app.extension.index.query.Queries.in;
import static run.halo.app.extension.index.query.Queries.not;
import static run.halo.app.extension.index.query.Queries.or;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.eqsl.EqslOperations;
import com.bi1kbu.qsl.eqsl.card.EqslCard;
import com.bi1kbu.qsl.eqsl.send.EqslSendAttempt;
import com.bi1kbu.qsl.exportcsv.CsvExports;
import com.bi1kbu.qsl.qso.CallsignSubject;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.PageRequestImpl;
import run.halo.app.extension.ReactiveExtensionClient;

/** An authorized summary projection, never a second owner of card or delivery state. */
@Component
public class CardRecordsQuery {
    private static final Sort RECORD_ORDER = Sort.by(Sort.Order.desc("recordCreatedAt"), Sort.Order.asc("metadata.name"));
    private static final Comparator<Object> RECORD_COMPARATOR = Comparator.comparing(CardRecordsQuery::createdAt,
        Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(CardRecordsQuery::id);
    public enum Form { PAPER, ELECTRONIC }
    public record Records(List<Object> items, int page, int size, long total) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Electronic(boolean sent, EqslSendAttempt.State lastAttempt, Instant acceptedAt,
                             boolean voided, String templateName) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ElectronicRecord(String cardId, String callsignId, String qsoId, String createdBy, Instant createdAt,
                                   boolean auditPending, Electronic electronic, CardModels.CardIdentity identity) { }
    public record QsoCards(List<ElectronicRecord> items) { }
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardService physical;
    private final EqslOperations operations;

    public CardRecordsQuery(ReactiveExtensionClient client, CallsignService callsigns,
                            CardService physical, EqslOperations operations) {
        this.client = client; this.callsigns = callsigns; this.physical = physical; this.operations = operations;
    }

    public Mono<Records> list(Actor actor, String scope, CardQuery query, Form form, boolean deleted, boolean pendingOnly) {
        // The original endpoint remains the bounded database page for explicitly paper-only queries.
        if (form == Form.PAPER || deleted) {
            return (deleted ? physical.deleted(actor, scope, query)
                : pendingOnly ? physical.pending(actor, scope, query) : physical.list(actor, scope, query))
                .map(page -> new Records(form == Form.ELECTRONIC ? List.of() : new ArrayList<>(page.items()),
                    query.page(), query.size(), form == Form.ELECTRONIC ? 0 : page.total()));
        }
        if (query.delivery() == null && !pendingOnly) {
            return window(actor, scope, query, form);
        }
        Mono<List<CardModels.CardListItem>> paper = form == Form.ELECTRONIC ? Mono.just(List.of())
            : physical.recordProjection(actor, scope, query, false, pendingOnly);
        Mono<List<ElectronicRecord>> electronic = supportsElectronic(query) ? electronic(actor, scope, null, query) : Mono.just(List.of());
        return paper.flatMap(paperCards -> electronic.map(electronicCards -> {
            var merged = new ArrayList<Object>(paperCards);
            electronicCards.stream().filter(card -> matchesState(card, query, pendingOnly)).forEach(merged::add);
            merged.sort(recordOrder(query));
            var page = merged.stream().skip((long) (query.page() - 1) * query.size()).limit(query.size()).toList();
            return new Records(page, query.page(), query.size(), merged.size());
        })).flatMap(result -> callsigns.requireCardAccessible(actor, scope).thenReturn(result));
    }

    public Mono<QsoCards> forQso(Actor actor, String scope, String qsoId) {
        String id = InputText.required(qsoId, "通联编号", 128);
        return electronic(actor, scope, id, null).map(QsoCards::new)
            .flatMap(result -> callsigns.requireCardAccessible(actor, scope).thenReturn(result));
    }

    Mono<List<CardExportRecord>> exportRecords(Actor actor, String scope, CardQuery query, Form form,
                                              boolean deleted, boolean pendingOnly, boolean unsentOnly) {
        if (unsentOnly && (form != Form.ELECTRONIC || deleted || pendingOnly || query.delivery() != null)) {
            return Mono.error(InputText.invalid("仅电子卡的普通列表支持按未发卡筛选"));
        }
        // Deleted takes precedence over pending in the existing list endpoint.
        Mono<List<CardExportRecord.Paper>> paper = form == Form.ELECTRONIC && !deleted
            ? Mono.just(List.of())
            : physical.recordExportProjection(actor, scope, query, deleted, !deleted && pendingOnly, CsvExports.LIMIT + 1L);
        return paper.flatMap(paperCards -> {
            var selected = new ArrayList<CardExportRecord>();
            if (form != Form.ELECTRONIC) { selected.addAll(paperCards); }
            if (selected.size() > CsvExports.LIMIT) { CsvExports.requireCount(selected.size()); }
            Mono<List<CardExportRecord.Electronic>> electronic = form == Form.PAPER || deleted
                ? Mono.just(List.of()) : electronicExport(actor, scope, query, pendingOnly, unsentOnly);
            return electronic.map(electronicCards -> {
                selected.addAll(electronicCards);
                CsvExports.requireCount(selected.size());
                if (form != Form.PAPER && !deleted) {
                    selected.sort((left, right) -> recordOrder(query).compare(left.summary(), right.summary()));
                }
                return List.copyOf(selected);
            });
        });
    }

    Mono<Void> requireExportRead(Actor actor, String scope, boolean deleted, List<CardExportRecord> records) {
        boolean includesDeleted = deleted || records.stream().anyMatch(record -> record instanceof CardExportRecord.Paper paper
            && paper.summary().deleted());
        return physical.requireExportRead(actor, scope, includesDeleted);
    }

    private Mono<List<CardExportRecord.Electronic>> electronicExport(Actor actor, String scope, CardQuery query,
                                                                    boolean pendingOnly, boolean unsentOnly) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, scope).thenMany(Flux.defer(() -> {
            if (!supportsElectronic(query)) { return Flux.empty(); }
            return client.listAll(EqslCard.class, electronicOptions(scope, query, Set.of()).build(), query.sort(RECORD_ORDER))
                .filter(card -> scope.equals(card.getSpec().callsignId()))
                .concatMap(card -> withHistory(summary(card)).map(record ->
                    new CardExportRecord.Electronic(record, card.getCurrentSnapshot().qso().qsoId(),
                        card.getVoided() ? null : card.getSpec().qsoId(), card.getCurrentSnapshot().png())))
                .filter(record -> matchesState(record.summary(), query, pendingOnly)
                    && (!unsentOnly || !record.summary().electronic().sent()))
                .take(CsvExports.LIMIT + 1L);
        })).collectList());
    }

    public Mono<Records> listUnsent(Actor actor, String scope, CardQuery query) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, scope)
            .thenMany(client.listAll(EqslSendAttempt.class, ListOptions.builder().andQuery(equal("spec.callsignId", scope))
                .andQuery(equal("state", EqslSendAttempt.State.ACCEPTED.name())).build(), Sort.unsorted()))
            .filter(attempt -> scope.equals(attempt.getSpec().callsignId()) && attempt.getState() == EqslSendAttempt.State.ACCEPTED)
            .map(attempt -> attempt.getSpec().cardId())
            .collect(HashSet<String>::new, HashSet::add)
            .flatMap(sentIds -> electronicWindow(scope, query, query.size(), query.page(), sentIds))
            .flatMap(page -> Flux.fromIterable(page.items()).concatMap(this::withHistory).cast(Object.class)
                .collectList().map(items -> new Records(items, query.page(), query.size(), page.total()))))
            .flatMap(result -> callsigns.requireCardAccessible(actor, scope).thenReturn(result));
    }

    private Mono<Records> window(Actor actor, String scope, CardQuery query, Form form) {
        long requested = (long) query.page() * query.size();
        int limit = (int) Math.min(requested, Integer.MAX_VALUE);
        Mono<CardModels.Cards> paper = form == Form.ELECTRONIC
            ? Mono.just(new CardModels.Cards(List.of(), 1, limit, 0)) : physical.recordWindow(actor, scope, query, limit);
        return paper.flatMap(paperCards -> operations.run(() -> callsigns.requireCardAccessible(actor, scope)
            .then(Mono.defer(() -> electronicWindow(scope, query, limit))).flatMap(electronicCards -> {
                var merged = new ArrayList<Object>(paperCards.items()); merged.addAll(electronicCards.items());
                merged.sort(recordOrder(query));
                return Flux.fromIterable(merged.stream().skip((long) (query.page() - 1) * query.size()).limit(query.size()).toList())
                    .concatMap(value -> value instanceof ElectronicRecord card ? withHistory(card).cast(Object.class) : Mono.just(value))
                    .collectList().map(items -> new Records(items, query.page(), query.size(), paperCards.total() + electronicCards.total()));
            }))).flatMap(result -> callsigns.requireCardAccessible(actor, scope).thenReturn(result));
    }

    private ListOptions.ListOptionsBuilder electronicOptions(String scope, CardQuery query, Set<String> excluded) {
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope));
        if (query != null && query.keyword() != null) {
            options.andQuery(or(contains("metadata.name", query.keyword()),
                contains("snapshotCallSubjectSearch", CallsignSubject.searchTerm(query.keyword()))));
        }
        if (!excluded.isEmpty()) { options.andQuery(not(in("metadata.name", Set.copyOf(excluded)))); }
        return options;
    }

    private Mono<ElectronicWindow> electronicWindow(String scope, CardQuery query, int size, int page, Set<String> excluded) {
        if (!supportsElectronic(query)) { return Mono.just(new ElectronicWindow(List.of(), 0)); }
        return client.listBy(EqslCard.class, electronicOptions(scope, query, excluded).build(),
                PageRequestImpl.of(page, size, query.sort(RECORD_ORDER)))
            .map(result -> new ElectronicWindow(result.getItems().stream().filter(card -> scope.equals(card.getSpec().callsignId()))
                .map(CardRecordsQuery::summary).toList(), result.getTotal()));
    }

    private Mono<ElectronicWindow> electronicWindow(String scope, CardQuery query, int limit) {
        if (!supportsElectronic(query)) { return Mono.just(new ElectronicWindow(List.of(), 0)); }
        var indexed = electronicOptions(scope, query, Set.of()).build(); int batchSize = Math.min(limit, 1000);
        var sort = query.sort(RECORD_ORDER);
        return client.listBy(EqslCard.class, indexed, PageRequestImpl.of(1, batchSize, sort)).flatMap(first -> {
            int batches = (int) ((Math.min((long) limit, first.getTotal()) + batchSize - 1) / batchSize);
            // A fixed batch size preserves Halo's page offsets; only the requested prefix is retained.
            return Flux.concat(Flux.fromIterable(first.getItems()), Flux.range(2, Math.max(0, batches - 1))
                    .concatMap(page -> client.listBy(EqslCard.class, indexed, PageRequestImpl.of(page, batchSize, sort))
                        .flatMapMany(result -> Flux.fromIterable(result.getItems()))))
                .take(limit).filter(card -> scope.equals(card.getSpec().callsignId())).map(CardRecordsQuery::summary)
                .collectList().map(items -> new ElectronicWindow(items, first.getTotal()));
        });
    }

    private record ElectronicWindow(List<ElectronicRecord> items, long total) { }

    private Mono<List<ElectronicRecord>> electronic(Actor actor, String scope, String qsoId, CardQuery query) {
        return operations.run(() -> callsigns.requireCardAccessible(actor, scope).flatMapMany(instance -> {
            var options = electronicOptions(scope, query, Set.of());
            if (qsoId != null) { options.andQuery(equal("spec.qsoId", qsoId)); }
            return client.listAll(EqslCard.class, options.build(), Sort.by("metadata.name"))
                .filter(card -> scope.equals(card.getSpec().callsignId()) && (qsoId == null || qsoId.equals(card.getSpec().qsoId())))
                .map(CardRecordsQuery::summary).concatMap(this::withHistory);
        }).sort(RECORD_COMPARATOR).collectList());
    }

    private Mono<ElectronicRecord> withHistory(ElectronicRecord card) {
        return client.listAll(EqslSendAttempt.class, ListOptions.builder()
                .andQuery(equal("spec.callsignId", card.callsignId())).andQuery(equal("spec.cardId", card.cardId())).build(), Sort.unsorted())
            .filter(attempt -> card.callsignId().equals(attempt.getSpec().callsignId()) && card.cardId().equals(attempt.getSpec().cardId()))
            .reduce(new AttemptSummary(false, null, null, null, null, false), AttemptSummary::include)
            .map(history -> new ElectronicRecord(card.cardId(), card.callsignId(), card.qsoId(), card.createdBy(), card.createdAt(),
                card.auditPending() || history.pending(), new Electronic(history.sent(), history.lastState(), history.acceptedAt(),
                    card.electronic().voided(), card.electronic().templateName()), card.identity()));
    }

    private record AttemptSummary(boolean sent, EqslSendAttempt.State lastState, Instant lastStartedAt,
                                  String lastId, Instant acceptedAt, boolean pending) {
        AttemptSummary include(EqslSendAttempt attempt) {
            Instant started = attempt.getSpec().startedAt(); String id = attempt.getMetadata().getName();
            int timeOrder = Comparator.nullsFirst(Comparator.<Instant>naturalOrder()).compare(started, lastStartedAt);
            boolean later = lastId == null || timeOrder > 0 || timeOrder == 0 && id.compareTo(lastId) > 0;
            Instant accepted = attempt.getAcceptedAt();
            if (acceptedAt != null && (accepted == null || acceptedAt.isAfter(accepted))) { accepted = acceptedAt; }
            return new AttemptSummary(sent || attempt.getState() == EqslSendAttempt.State.ACCEPTED,
                later ? attempt.getState() : lastState, later ? started : lastStartedAt, later ? id : lastId,
                accepted, pending || attempt.getPendingAudit() != null);
        }
    }

    private static ElectronicRecord summary(EqslCard card) {
        var snapshot = card.getCurrentSnapshot();
        var qso = snapshot.qso().data();
        var identity = new CardModels.CardIdentity(calls(qso.call()), calls(qso.stationCallsign()),
            qso.activityId() == null ? List.of() : List.of(new CardModels.CardActivity(qso.activityId(), qso.activityName())),
            null, new CardModels.SingleQso(qso.qsoDate(), qso.timeOn(), qso.band(), qso.mode()), null, null);
        return new ElectronicRecord(card.getMetadata().getName(), card.getSpec().callsignId(), card.getSpec().qsoId(),
            card.getSpec().createdBy(), card.getSpec().createdAt(), card.getPendingAudit() != null,
            new Electronic(false, null, null, card.getVoided(), snapshot.template().name()), identity);
    }

    public static String snapshotCallSubjectSearch(EqslCard card) {
        var qso = card.getCurrentSnapshot().qso();
        return Stream.of(qso.counterpartSubject(), qso.stationSubject()).filter(Objects::nonNull)
            .distinct().collect(Collectors.joining("\0"));
    }

    private static boolean supportsElectronic(CardQuery query) {
        return !query.eyeballOnly() && query.cardDesignId() == null && query.exchangeId() == null
            && (query.type() == null || query.type() == Card.Type.QSL)
            && query.released() == null && query.stage() != Card.Stage.CREATION;
    }

    private static boolean matchesState(ElectronicRecord card, CardQuery query, boolean pendingOnly) {
        if (query.delivery() != null && (query.delivery() != CardQuery.Delivery.VOIDED || !card.electronic().voided())) { return false; }
        return !pendingOnly || card.auditPending();
    }
    private static List<String> calls(String call) { return call == null || call.isBlank() ? List.of() : List.of(call); }
    private static Instant createdAt(Object value) {
        return value instanceof ElectronicRecord card ? card.createdAt() : ((CardModels.CardListItem) value).createdAt();
    }
    private static String id(Object value) {
        return value instanceof ElectronicRecord card ? card.cardId() : ((CardModels.CardListItem) value).cardId();
    }
    private static Comparator<Object> recordOrder(CardQuery query) {
        if (query.idOrder() == null) { return RECORD_COMPARATOR; }
        Comparator<Object> order = Comparator.comparing(CardRecordsQuery::id);
        return query.idOrder().isAscending() ? order : order.reversed();
    }
}
