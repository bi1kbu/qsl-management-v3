package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import com.bi1kbu.qsl.parcel.ParcelCardRelations;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Card association writes and their audit acknowledgements, under Card -> Received locks. */
final class ReceivedCardWrites {
    private final ReactiveExtensionClient client;
    private final CardOperations cards;
    private final AuditWriter audit;
    private final ParcelCardRelations parcels;

    ReceivedCardWrites(ReactiveExtensionClient client, CardOperations cards, AuditWriter audit) {
        this.client = client;
        this.cards = cards;
        this.audit = audit;
        this.parcels = new ParcelCardRelations(client);
    }

    Mono<Void> requireParcelReady(Card card) {
        return parcels.forCard(card.getSpec().callsignId(), card.getMetadata().getName())
            .doOnNext(ParcelCardRelations.Relation::requireReady).then();
    }

    Mono<Card> attach(Card card, Card.ReceivedLink link, String action, String eventId,
                      List<ReceivedCardModels.Difference> differences, List<AuditEvent.Change> otherChanges) {
        var old = currentIds(card);
        var history = new ArrayList<>(card.getReceivedLinks());
        history.add(link);
        card.setReceivedLinks(history);
        var changes = new ArrayList<>(List.of(
            new AuditEvent.Change("receivedItemId", null, link.receivedItemId()),
            new AuditEvent.Change("receivedNumber", null, link.receivedNumber()),
            new AuditEvent.Change("receivedVersion", null, link.receivedVersion().toString()),
            new AuditEvent.Change("currentReceivedIds", old, currentIds(card))));
        if (link.reason() != null) { changes.add(new AuditEvent.Change("reason", null, link.reason())); }
        if (!differences.isEmpty()) { changes.add(new AuditEvent.Change("differences", null, differences.toString())); }
        changes.addAll(otherChanges);
        return write(card, link.actor(), link.at(), action, eventId, changes);
    }

    Mono<Card> detach(Card card, String receivedId, Card.ReceivedUnlink unlink, String action, String eventId,
                      List<AuditEvent.Change> otherChanges) {
        String old = currentIds(card);
        card.setReceivedLinks(card.getReceivedLinks().stream().map(link -> receivedId.equals(link.receivedItemId())
            && link.unlink() == null ? link.unlinked(unlink) : link).toList());
        var changes = new ArrayList<>(List.of(
            new AuditEvent.Change("receivedItemId", receivedId, null),
            new AuditEvent.Change("currentReceivedIds", old, currentIds(card)),
            new AuditEvent.Change("reason", null, unlink.reason())));
        changes.addAll(otherChanges);
        return write(card, unlink.actor(), unlink.at(), action, eventId, changes);
    }

    private Mono<Card> write(Card card, String actor, Instant at, String action, String eventId,
                             List<AuditEvent.Change> changes) {
        // Recovery can finish an old request after another non-association card action.
        Instant updatedAt = card.getSpec().updatedAt();
        if (updatedAt == null || !at.isBefore(updatedAt)) {
            card.setSpec(card.getSpec().editedBy(actor, at));
        }
        card.setPendingAudit(new AuditEvent(eventId, at, actor, card.getSpec().callsignId(), "Card",
            card.getMetadata().getName(), action, changes));
        return cards.write(client.update(card)).flatMap(value -> acknowledge(value, eventId));
    }

    Mono<Card> acknowledge(Card card, String eventId) {
        if (card.getPendingAudit() == null || !eventId.equals(card.getPendingAudit().id())) { return Mono.just(card); }
        return requireParcelReady(card).then(Mono.defer(() -> audit.append(card.getPendingAudit())
            .then(Mono.defer(() -> {
                card.setPendingAudit(null);
                return cards.write(client.update(card));
            })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "关联业务已保存，审计追加或确认失败；请查询卡片状态并补记，勿重复办理", error))));
    }

    static String eventId(String cardId, String action, String requestId) {
        return cardId + ":received-" + action + ":" + requestId;
    }

    private static String currentIds(Card card) {
        return String.join(",", card.currentReceivedIds().stream().sorted().toList());
    }
}
