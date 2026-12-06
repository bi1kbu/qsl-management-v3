package com.bi1kbu.qsl.card;

import static run.halo.app.extension.index.query.Queries.equal;

import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.received.ReceivedFields;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** Automatic matching uses existing card snapshots and never creates another business record. */
public final class ReceivedCardMatching {
    static final String AUDIT_ACTION = "AUTO_LINK_RECEIVED";
    static final Sort CANDIDATE_ORDER = Sort.by(Sort.Order.desc("metadata.creationTimestamp"),
        Sort.Order.asc("metadata.name"));

    private final ReactiveExtensionClient client;
    private final CardOperations cards;
    private final ReceivedOperations received;
    private final ReceivedCardLinks links;
    private final ReceivedCardWrites writes;

    public ReceivedCardMatching(ReactiveExtensionClient client, CardOperations cards, ReceivedOperations received,
                                ReceivedCardLinks links, AuditWriter audit) {
        this.client = client;
        this.cards = cards;
        this.received = received;
        this.links = links;
        this.writes = new ReceivedCardWrites(client, cards, audit);
    }

    record Inspection(ReceivedCardModels.MatchStatus status, List<Card> candidates) { }

    Mono<Inspection> inspect(ReceivedItem item) {
        if (item.pendingMove() != null || item.isSoftDeleted()) {
            return Mono.just(new Inspection(ReceivedCardModels.MatchStatus.UNAVAILABLE, List.of()));
        }
        if (item.isMatchPending() || item.getPendingAudit() != null) {
            return Mono.just(new Inspection(ReceivedCardModels.MatchStatus.PENDING, List.of()));
        }
        return links.forReceived(item.getSpec().callsignId(), item.getMetadata().getName(), true).flatMap(current -> {
            if (!current.isEmpty()) {
                boolean pending = current.stream().anyMatch(card -> autoAuditFor(item, card));
                return Mono.just(new Inspection(pending ? ReceivedCardModels.MatchStatus.PENDING
                    : ReceivedCardModels.MatchStatus.LINKED, List.of()));
            }
            if (!hasMatchKey(item.getSpec().fields())) {
                return Mono.just(new Inspection(ReceivedCardModels.MatchStatus.MANUAL, List.of()));
            }
            return eligibleCards(item).map(candidates -> new Inspection(candidates.isEmpty()
                ? ReceivedCardModels.MatchStatus.UNMATCHED : ReceivedCardModels.MatchStatus.CANDIDATES, candidates));
        });
    }

    /** Called with both operations held, after the receipt's own creation audit is durable. */
    public Mono<ReceivedItem> afterReceivedCreatedWithinOperations(ReceivedItem item) {
        return item.isMatchPending() && item.getPendingAudit() == null && item.pendingMove() == null
            ? finishReceipt(item, item.getSpec().createdBy()) : Mono.just(item);
    }

    Mono<ReceivedItem> rematch(ReceivedItem item, String actor) {
        ReceivedCardLinks.requireNoPendingMove(item);
        if (item.isMatchPending()) { return finishReceipt(item, actor); }
        item.setMatchPending(true);
        return received.write(client.update(item)).flatMap(value -> finishReceipt(value, actor));
    }

    private Mono<ReceivedItem> finishReceipt(ReceivedItem item, String actor) {
        return match(item, actor).then(Mono.defer(() -> {
            item.setMatchPending(false);
            return received.write(client.update(item));
        }));
    }

    /** CardService owns CardOperations and has authorized the creation or replay. */
    public Mono<Card> afterCardCreated(Card card) {
        return card.isReceivedMatchPending() ? received.run(() -> afterCardCreatedWithinOperations(card)) : Mono.just(card);
    }

    public Mono<Card> afterCardCreatedWithinOperations(Card card) {
        return resumeCard(card, card.getSpec().createdBy());
    }

    Mono<Card> resumeCard(Card card, String actor) {
        if (!card.isReceivedMatchPending()) { return Mono.just(card); }
        var pending = card.getPendingAudit();
        Mono<Card> ready = pending == null ? Mono.just(card)
            : AUDIT_ACTION.equals(pending.action()) ? writes.acknowledge(card, pending.id())
            : Mono.error(ReceivedCardLinks.conflict("卡片尚有审计待补记，请先补记"));
        return ready.flatMap(value -> reverseMatch(value, actor)).flatMap(value -> {
            value.setReceivedMatchPending(false);
            return cards.write(client.update(value));
        });
    }

    private Mono<Card> reverseMatch(Card card, String actor) {
        var subjects = card.counterpartSubjects();
        if (subjects.size() != 1 || !card.ownsCurrentRelations() || card.getSpec().deleted()) { return Mono.just(card); }
        String cardId = card.getMetadata().getName();
        String scope = card.getSpec().callsignId();
        String subject = subjects.iterator().next();
        String kind = card.type() == Card.Type.QSL ? "QSL" : "EYEBALL";
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(equal("softDeleted", "false")).andQuery(equal("spec.fields.kind", kind))
            .andQuery(equal("callSubject", subject)).build();
        return client.listAll(ReceivedItem.class, options, Sort.by(Sort.Order.asc("spec.sequence")))
            .filter(item -> scope.equals(item.getSpec().callsignId()) && matches(item.getSpec().fields(), card))
            .filter(item -> !ReceivedCardLinks.manuallyEnded(card, item.getMetadata().getName()))
            .concatMap(item -> match(item, actor)).then(Mono.defer(() -> client.fetch(Card.class, cardId)))
            .switchIfEmpty(Mono.error(ReceivedCardLinks.unavailable("匹配后无法核对原卡片")));
    }

    private Mono<Void> match(ReceivedItem item, String actor) {
        if (item.isSoftDeleted() || item.getPendingAudit() != null || item.pendingMove() != null
            || !hasMatchKey(item.getSpec().fields())) { return Mono.empty(); }
        return links.forReceived(item.getSpec().callsignId(), item.getMetadata().getName(), true).flatMap(current -> {
            if (!current.isEmpty()) {
                return Flux.fromIterable(current).filter(card -> autoAuditFor(item, card))
                    .concatMap(card -> writes.acknowledge(card, card.getPendingAudit().id())).then();
            }
            return eligibleCards(item).flatMap(candidates -> candidates.size() == 1
                ? attach(item, candidates.getFirst(), actor).then() : Mono.empty());
        });
    }

    private Mono<List<Card>> eligibleCards(ReceivedItem item) {
        String scope = item.getSpec().callsignId();
        String id = item.getMetadata().getName();
        var fields = item.getSpec().fields();
        var options = ListOptions.builder().andQuery(equal("spec.callsignId", scope))
            .andQuery(equal("voided", "false")).andQuery(equal("spec.released", "false"))
            .andQuery(equal("spec.deleted", "false")).andQuery(equal("auditPending", "false"))
            .andQuery(equal("snapshotCallSubjects", fields.callSubject())).build();
        return client.listAll(Card.class, options, CANDIDATE_ORDER)
            .filter(card -> scope.equals(card.getSpec().callsignId()) && card.ownsCurrentRelations()
                && !card.getSpec().deleted() && card.getPendingAudit() == null
                && !ReceivedCardLinks.manuallyEnded(card, id) && matches(fields, card))
            .collectList();
    }

    public static boolean hasMatchKey(ReceivedFields fields) {
        return fields.kind() != null && fields.kind() != ReceivedItem.Kind.OTHER && fields.callSubject() != null;
    }

    static boolean matches(ReceivedFields fields, Card card) {
        if (!hasMatchKey(fields) || !ReceivedCardLinks.differences(fields, card).isEmpty()) { return false; }
        if (fields.kind() == ReceivedItem.Kind.QSL) { return true; }
        return switch (fields.source() == null ? "" : fields.source()) {
            case "ONLINE_EYEBALL" -> card.type() == Card.Type.EYEBALL_ONLINE;
            case "OFFLINE_EYEBALL" -> card.type() == Card.Type.EYEBALL_OFFLINE;
            default -> true;
        };
    }

    private Mono<Card> attach(ReceivedItem item, Card card, String actor) {
        var cardId = card.getMetadata().getName();
        var itemId = item.getMetadata().getName();
        var requestId = requestId(cardId, itemId);
        var link = new Card.ReceivedLink(requestId, itemId, ReceivedItem.number(item.getSpec().sequence()),
            card.getMetadata().getVersion(), item.getMetadata().getVersion(), null, actor, Instant.now(), null);
        return writes.requireParcelReady(card).then(Mono.defer(() -> writes.attach(card, link, AUDIT_ACTION,
            ReceivedCardWrites.eventId(cardId, "auto", requestId), List.of(), List.of())));
    }

    private static boolean autoAuditFor(ReceivedItem item, Card card) {
        var pending = card.getPendingAudit();
        String cardId = card.getMetadata().getName();
        return pending != null && AUDIT_ACTION.equals(pending.action()) && pending.id().equals(
            ReceivedCardWrites.eventId(cardId, "auto", requestId(cardId, item.getMetadata().getName())));
    }

    private static String requestId(String cardId, String itemId) {
        return UUID.nameUUIDFromBytes(("auto-received:" + cardId + ":" + itemId).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
