package com.bi1kbu.qsl.parcel;

import static com.bi1kbu.qsl.parcel.ParcelPacking.conflict;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.card.CardOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Physical custody changes only Parcel facts. Card content, production and stock never change. */
final class ParcelMovements {
    private final ReactiveExtensionClient client;
    private final CardOperations operations;
    private final CardPacking cards;
    private final ParcelAccess access;
    private final ParcelAudits audits;
    private final ParcelResending resending;

    ParcelMovements(ReactiveExtensionClient client, CardOperations operations, CardPacking cards,
                    ParcelAccess access, ParcelAudits audits, ParcelResending resending) {
        this.client = client; this.operations = operations; this.cards = cards;
        this.access = access; this.audits = audits; this.resending = resending;
    }

    Mono<Parcel> remove(Actor actor, String scope, Parcel parcel, ParcelModels.MoveCard input) {
        return access.requireWrite(actor, scope, parcel).then(Mono.defer(() -> {
            identity(parcel, input.requestId()); version(input.version()); version(input.cardVersion());
            String cardId = InputText.required(input.cardId(), "卡片ID", 128);
            var prior = parcel.getRemovals().stream().filter(item -> item.requestId().equals(input.requestId())).findFirst();
            if (prior.isPresent()) {
                var old = prior.get();
                sameRequest(old.actor(), old.cardId(), old.version(), old.cardVersion(), actor, cardId, input.version(), input.cardVersion());
                return complete(parcel, "REMOVE_CARD", input.requestId());
            }
            writable(parcel, input.version());
            if (parcel.getSpec().dispatch() != null) { throw conflict("包裹已经投递；实际收到原卡后请登记取回"); }
            var group = member(parcel, cardId);
            return physical(group.callsignId(), cardId, input.cardVersion()).flatMap(card -> {
                Instant now = Instant.now();
                parcel.setAssignments(ParcelAssignments.capture(parcel));
                parcel.setSpec(parcel.getSpec().returned(cardId, actor.username(), now));
                var history = new ArrayList<>(parcel.getRemovals());
                history.add(new Parcel.Removal(input.requestId(), cardId, input.version(), input.cardVersion(), actor.username(), now));
                parcel.setRemovals(history);
                queue(parcel, actor, now, "REMOVE_CARD", input.requestId(), group.callsignId(), cardId, List.of());
                return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
            });
        }));
    }

    Mono<Parcel> recall(Actor actor, String scope, Parcel parcel, ParcelModels.RecallCard input) {
        return access.requireWrite(actor, scope, parcel).then(Mono.defer(() -> {
            identity(parcel, input.requestId()); version(input.version()); version(input.cardVersion());
            String cardId = InputText.required(input.cardId(), "卡片ID", 128);
            String note = InputText.optional(input.note(), "取回备注", 2000);
            var prior = parcel.getRecalls().stream().filter(item -> item.requestId().equals(input.requestId())).findFirst();
            if (prior.isPresent()) {
                var old = prior.get();
                sameRequest(old.actor(), old.cardId(), old.version(), old.cardVersion(), actor, cardId, input.version(), input.cardVersion());
                if (!Objects.equals(old.note(), note)) { throw conflict("此取回请求编号已用于其他备注"); }
                return complete(parcel, "RECALL_CARD", input.requestId());
            }
            writable(parcel, input.version());
            var group = member(parcel, cardId);
            if (parcel.getSpec().dispatch() == null) { throw conflict("尚未投递的卡片请使用移出待寄"); }
            if (group.receipt() != null) { throw conflict("此组已经确认收到，不能登记原卡取回"); }
            if (parcel.activeRecall(cardId) != null) { throw conflict("此卡本次寄送已经登记取回"); }
            return physical(group.callsignId(), cardId, input.cardVersion()).flatMap(card -> {
                Instant now = Instant.now();
                var history = new ArrayList<>(parcel.getRecalls());
                history.add(new Parcel.Recall(input.requestId(), cardId, input.version(), input.cardVersion(), actor.username(), now, note, null));
                parcel.setRecalls(history);
                parcel.setSpec(parcel.getSpec().edited(parcel.getSpec().contact(), actor.username(), now));
                queue(parcel, actor, now, "RECALL_CARD", input.requestId(), group.callsignId(), cardId,
                    List.of(new AuditEvent.Change("recall.note", null, note)));
                return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
            });
        }));
    }

    Mono<Parcel> cancelRecall(Actor actor, String scope, Parcel parcel, ParcelModels.CancelRecall input) {
        return access.requireManagement(actor, scope, parcel).then(Mono.defer(() -> {
            identity(parcel, input.requestId()); version(input.version());
            String reason = InputText.required(input.reason(), "撤销取回原因", 2000);
            var recall = parcel.getRecalls().stream().filter(item -> item.requestId().equals(input.recallId())).findFirst()
                .orElseThrow(() -> InputText.invalid("须指定本包裹的取回登记"));
            if (recall.cancellation() != null) {
                var old = recall.cancellation();
                if (!old.requestId().equals(input.requestId()) || !old.version().equals(input.version())
                    || !old.actor().equals(actor.username()) || !old.reason().equals(reason)) { throw conflict("该取回登记已经撤销，请核对原操作"); }
                return complete(parcel, "CANCEL_RECALL", input.requestId());
            }
            writable(parcel, input.version());
            if (parcel.getRecalls().stream().anyMatch(item -> item.cancellation() != null
                && item.cancellation().requestId().equals(input.requestId()))) {
                throw conflict("此撤销请求编号已用于其他取回登记");
            }
            var owner = member(parcel, recall.cardId()).callsignId();
            return resending.history(owner, recall.cardId()).doOnNext(history -> {
                if (ParcelResending.repacked(history, parcel.getMetadata().getName(), recall.requestId())) {
                    throw conflict("原卡曾再次入包，不能撤销这次取回登记；即使随后移出也须保留取回历史");
                }
            }).then(cards.requireOwned(owner, recall.cardId())).flatMap(card -> {
                if (card.voided() || card.getSpec().released() || card.getPendingAudit() != null) {
                    throw conflict("原卡已作废、释放或有待补审计，不能撤销取回");
                }
                if (CardDelivery.handedOver(card)) {
                    throw conflict("原卡已面交，不能撤销此前的取回登记");
                }
                Instant now = Instant.now();
                var cancellation = new Parcel.RecallCancellation(input.requestId(), input.version(), reason, actor.username(), now);
                parcel.setRecalls(parcel.getRecalls().stream().map(item -> item.requestId().equals(recall.requestId())
                    ? item.cancelled(cancellation) : item).toList());
                parcel.setSpec(parcel.getSpec().edited(parcel.getSpec().contact(), actor.username(), now));
                queue(parcel, actor, now, "CANCEL_RECALL", input.requestId(), owner, recall.cardId(), List.of(
                    new AuditEvent.Change("recallId", recall.requestId(), recall.requestId()),
                    new AuditEvent.Change("cancellation.reason", null, reason)));
                return operations.write(client.update(parcel)).flatMap(audits::savePendingAudit);
            });
        }));
    }

    private Mono<Card> physical(String scope, String cardId, Long cardVersion) {
        return cards.requireOwned(scope, cardId).doOnNext(card -> {
            if (!cardVersion.equals(card.getMetadata().getVersion())) { throw conflict("卡片版本已经变化，请重新核对"); }
            if (card.getSpec().stage() != Card.Stage.MADE || card.getProduction() == null
                || card.voided() || card.getSpec().released() || card.getPendingAudit() != null) {
                throw conflict("卡片须已制卡、未作废或释放，且审计完整");
            }
        });
    }

    private void queue(Parcel parcel, Actor actor, Instant at, String action, String requestId,
                       String scope, String cardId, List<AuditEvent.Change> local) {
        audits.queueAudit(parcel, actor.username(), at, action, action.toLowerCase(java.util.Locale.ROOT) + ":" + requestId,
            action.equals("REMOVE_CARD") ? List.of(new AuditEvent.Change("movementRequestId", null, requestId),
                new AuditEvent.Change("terminated", "false", Boolean.toString(parcel.getSpec().terminated())))
                : List.of(new AuditEvent.Change("movementRequestId", null, requestId)), owner -> {
                if (!owner.equals(scope)) { return List.of(); }
                var changes = new ArrayList<>(local);
                changes.addFirst(new AuditEvent.Change("cardId", cardId, cardId));
                if (action.equals("REMOVE_CARD")) { changes.add(new AuditEvent.Change("cardIds", cardId, null)); }
                if (action.equals("RECALL_CARD")) { changes.add(new AuditEvent.Change("recall.cardId", null, cardId)); }
                if (action.equals("CANCEL_RECALL")) { changes.add(new AuditEvent.Change("cancellation.at", null, at.toString())); }
                return changes;
            });
    }

    private Mono<Parcel> complete(Parcel parcel, String action, String requestId) {
        if (parcel.pendingEvents().stream().anyMatch(event -> !event.action().equals(action)
            || event.changes().stream().noneMatch(change -> change.field().equals("movementRequestId") && requestId.equals(change.after())))) {
            return Mono.error(conflict("包裹尚有其他操作审计待补记，请先恢复该操作"));
        }
        return audits.savePendingAudit(parcel);
    }

    private static void identity(Parcel parcel, String requestId) { RequestIdentity.name("movement", parcel.getMetadata().getName(), requestId); }
    private static void version(Long value) { if (value == null || value < 0) { throw InputText.invalid("须提供当前版本"); } }
    private static void writable(Parcel parcel, Long version) {
        if (parcel.auditPending()) { throw conflict("包裹审计尚未完成，请先补记"); }
        if (!version.equals(parcel.getMetadata().getVersion())) { throw conflict("包裹版本已变化，请重新核对"); }
    }
    private static Parcel.ConfirmationGroup member(Parcel parcel, String cardId) {
        return parcel.getSpec().groups().stream().filter(group -> group.cardIds().contains(cardId)).findFirst()
            .orElseThrow(() -> conflict("此卡不是本次寄送的成员"));
    }
    private static void sameRequest(String actor, String card, Long version, Long cardVersion, Actor inputActor,
                                    String inputCard, Long inputVersion, Long inputCardVersion) {
        if (!actor.equals(inputActor.username()) || !card.equals(inputCard) || !version.equals(inputVersion)
            || !cardVersion.equals(inputCardVersion)) { throw conflict("此请求编号已用于其他操作内容"); }
    }
}
