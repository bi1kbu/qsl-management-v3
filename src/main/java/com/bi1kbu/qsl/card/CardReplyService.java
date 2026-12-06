package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.api.RequestIdentity;
import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.callsign.CallsignService;
import com.bi1kbu.qsl.callsign.PermissionNode;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import com.bi1kbu.qsl.qso.QsoOperations;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import com.bi1kbu.qsl.security.AccessControl.Actor;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;
import run.halo.app.infra.utils.JsonUtils;

/** A manual reply creates one card with its first received-item association in the same write. */
@Component
public class CardReplyService {
    private final ReactiveExtensionClient client;
    private final CallsignService callsigns;
    private final CardService cards;
    private final CardOperations operations;
    private final ReceivedOperations receivedOperations;
    private final QsoOperations qsoOperations;
    private final ReceivedCardLinks links;

    public CardReplyService(ReactiveExtensionClient client, CallsignService callsigns, CardService cards,
                            CardOperations operations, ReceivedOperations receivedOperations,
                            QsoOperations qsoOperations, ReceivedCardLinks links) {
        this.client = client;
        this.callsigns = callsigns;
        this.cards = cards;
        this.operations = operations;
        this.receivedOperations = receivedOperations;
        this.qsoOperations = qsoOperations;
        this.links = links;
    }

    public Mono<CardModels.CardView> qsl(Actor actor, String scope, String receivedId,
                                        CardReplyModels.ReplyQsl input) {
        return operations.run(() -> receivedOperations.run(() ->
            callsigns.requireOperation(actor, scope, PermissionNode.P03).flatMap(instance -> {
                if (input.card() == null) { throw InputText.invalid("须选择真实QSO并提供回卡内容"); }
                var command = input.card();
                String id = RequestIdentity.name("received-reply", scope + ":" + actor.username(), command.requestId());
                requireVersion(input.receivedVersion());
                String reason = InputText.optional(input.reason(), "关联原因", 2000);
                var canonical = new CardModels.CreateCard(command.requestId(), command.cardDesignId(), command.qsoIds(),
                    command.qsoVersions() == null ? null : new TreeMap<>(command.qsoVersions()),
                    command.designVersion());
                String digest = RequestIdentity.digest("QSL", receivedId, input.receivedVersion().toString(),
                    reason, JsonUtils.objectToJson(canonical));
                return replay(actor, scope, id, receivedId, digest)
                    .switchIfEmpty(Mono.defer(() -> qsoOperations.run(() ->
                        cards.draftQslCard(actor, scope, id, command)
                            .flatMap(card -> attach(actor, scope, card, receivedId, input.receivedVersion(),
                                command.requestId(), reason, digest))
                            .flatMap(cards::saveNewCardWithinReceivedOperation))))
                    .flatMap(cards::cardView);
            })));
    }

    public Mono<CardModels.CardView> eyeball(Actor actor, String scope, String receivedId,
                                            CardReplyModels.ReplyEyeball input) {
        return operations.run(() -> receivedOperations.run(() ->
            callsigns.requireOperation(actor, scope, PermissionNode.P03).flatMap(instance -> {
                String id = RequestIdentity.name("received-reply", scope + ":" + actor.username(), input.requestId());
                String designId = InputText.required(input.cardDesignId(), "卡款编号", 128);
                requireVersion(input.receivedVersion());
                if (input.kind() == null) { throw InputText.invalid("请选择线上寄送或线下面交"); }
                var fields = EyeballFields.validate(input.fields());
                String occasion = input.kind() == EyeballExchange.Kind.OFFLINE
                    ? InputText.required(input.occasion(), "交换场合名称", 500)
                    : InputText.optional(input.occasion(), "交换场合名称", 500);
                if (input.kind() == EyeballExchange.Kind.ONLINE && occasion != null) {
                    throw InputText.invalid("线上眼球卡不保存线下交换场合");
                }
                String reason = InputText.optional(input.reason(), "关联原因", 2000);
                var canonical = new CardReplyModels.ReplyEyeball(input.requestId(), designId,
                    input.designVersion(), input.receivedVersion(), input.kind(),
                    fields, occasion, reason);
                String digest = RequestIdentity.digest("EYEBALL", receivedId, JsonUtils.objectToJson(canonical));
                return replay(actor, scope, id, receivedId, digest).switchIfEmpty(Mono.defer(() ->
                    cards.draftEyeballCard(actor, scope, id, designId, input.designVersion(),
                        new Card.EyeballSnapshot(null, fields, input.kind(), occasion))
                        .flatMap(card -> attach(actor, scope, card, receivedId, input.receivedVersion(),
                            input.requestId(), reason, digest))
                        .flatMap(cards::saveNewCardWithinReceivedOperation)))
                    .flatMap(cards::cardView);
            })));
    }

    private Mono<Card> replay(Actor actor, String scope, String id, String receivedId, String digest) {
        return client.fetch(Card.class, id).flatMap(card -> {
            var source = card.getReceivedReply();
            if (!scope.equals(card.getSpec().callsignId()) || !actor.username().equals(card.getSpec().createdBy())
                || source == null || !receivedId.equals(source.receivedItemId()) || !digest.equals(source.digest())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此请求编号已用于其他回卡内容，请重新发起");
            }
            // Source edits, unlinking and release never turn a replay into a fresh card or association.
            return cards.replayCreationWithinReceivedOperation(actor, card);
        });
    }

    private Mono<Card> attach(Actor actor, String scope, Card card, String receivedId, Long version,
                              String requestId, String reason, String digest) {
        var creation = card.getPendingAudit();
        // The creation event is only a draft: association validation precedes the first storage write.
        card.setPendingAudit(null);
        return links.prepareNewCard(actor, scope, card, receivedId, version, requestId, reason).map(prepared -> {
            card.setReceivedLinks(List.of(prepared.link()));
            card.setReceivedReply(new Card.ReceivedReply(receivedId,
                ReceivedItem.number(prepared.received().getSpec().sequence()), digest));
            var changes = new ArrayList<>(creation.changes());
            changes.add(new AuditEvent.Change("receivedReply.receivedItemId", null, receivedId));
            changes.add(new AuditEvent.Change("receivedLinks", null, JsonUtils.objectToJson(card.getReceivedLinks())));
            if (!prepared.differences().isEmpty()) {
                changes.add(new AuditEvent.Change("receivedLink.differences", null,
                    JsonUtils.objectToJson(prepared.differences())));
            }
            if (reason != null) {
                changes.add(new AuditEvent.Change("receivedLink.reason", null, reason));
            }
            card.setPendingAudit(new AuditEvent(creation.id(), creation.occurredAt(), creation.actor(), creation.callsignId(),
                creation.resource(), creation.objectId(), creation.action(), changes));
            return card;
        });
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 0) { throw InputText.invalid("须提供当前收到实物版本"); }
    }
}
