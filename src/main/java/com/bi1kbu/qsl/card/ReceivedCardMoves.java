package com.bi1kbu.qsl.card;

import static com.bi1kbu.qsl.card.ReceivedCardLinks.conflict;
import static com.bi1kbu.qsl.card.ReceivedCardWrites.eventId;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.received.ReceivedCardMove;
import com.bi1kbu.qsl.received.ReceivedItem;
import com.bi1kbu.qsl.received.ReceivedOperations;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Executes one stored movement of an association, replaying the two card writes by command identity. */
final class ReceivedCardMoves {
    private final ReactiveExtensionClient client;
    private final ReceivedOperations operations;
    private final ReceivedCardLinks links;
    private final ReceivedCardWrites writes;

    ReceivedCardMoves(ReactiveExtensionClient client, ReceivedOperations operations, ReceivedCardLinks links,
                      ReceivedCardWrites writes) {
        this.client = client;
        this.operations = operations;
        this.links = links;
        this.writes = writes;
    }

    Mono<ReceivedCardModels.MoveResult> start(ReceivedItem item, Card source, Card target, ReceivedCardMove move) {
        String scope = item.getSpec().callsignId();
        String itemId = item.getMetadata().getName();
        ReceivedCardLinks.requireNoPendingMove(item);
        ReceivedCardLinks.requireReceivedVersion(item, move.receivedVersion());
        if (!move.sourceCardVersion().equals(source.getMetadata().getVersion())
            || !move.targetCardVersion().equals(target.getMetadata().getVersion())) {
            throw conflict("原卡片或目标卡片已修改，请重新读取");
        }
        requireSource(source, itemId);
        ReceivedCardLinks.requireLinkable(target, itemId);
        requireUnusedOnCard(source, move.requestId());
        requireUnusedOnCard(target, move.requestId());
        return links.requireUnusedRequest(scope, itemId, move.requestId())
            .then(links.requireNoPendingMove(scope, move.sourceCardId()))
            .then(links.requireNoPendingMove(scope, move.targetCardId()))
            .then(writes.requireParcelReady(source)).then(writes.requireParcelReady(target))
            .then(Mono.defer(() -> {
                var commands = new ArrayList<>(item.getCardMoves());
                commands.add(move);
                item.setCardMoves(commands);
                return operations.write(client.update(item));
            })).flatMap(saved -> Mono.defer(() -> finish(saved, source, target, move))
                .onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "卡片迁移已记录，请继续原请求", error)));
    }

    Mono<ReceivedCardModels.MoveResult> finish(ReceivedItem item, Card source, Card target, ReceivedCardMove move) {
        if (!move.pending()) { return Mono.just(ReceivedCardModels.MoveResult.from(move)); }
        String itemId = item.getMetadata().getName();
        if (item.isSoftDeleted() || item.getPendingAudit() != null) { throw conflict("此来物暂时不能继续移动关联"); }
        // Check the target again before the source write. A saved target step can only be from this command.
        var targetLink = target.getReceivedLinks().stream().filter(link -> move.requestId().equals(link.requestId())
            && itemId.equals(link.receivedItemId())).findFirst();
        if (targetLink.isEmpty()) { ReceivedCardLinks.requireLinkable(target, itemId); }
        else if (targetLink.get().unlink() != null || !target.currentReceivedIds().contains(itemId)) {
            throw conflict("移动已写入的目标关系发生变化，须人工核对");
        }
        String sourceEvent = eventId(move.sourceCardId(), "move-from", move.requestId());
        String targetEvent = eventId(move.targetCardId(), "move-to", move.requestId());
        return writes.requireParcelReady(source).then(writes.requireParcelReady(target))
            .then(Mono.defer(() -> detach(source, itemId, move, sourceEvent)))
            .then(Mono.defer(() -> targetLink.isPresent() ? writes.acknowledge(target, targetEvent)
                : attach(item, target, move, targetEvent)))
            .then(Mono.defer(() -> {
                var completed = move.completed(Instant.now());
                item.setCardMoves(item.getCardMoves().stream().map(command -> command.requestId().equals(move.requestId())
                    ? completed : command).toList());
                return operations.write(client.update(item)).map(saved -> ReceivedCardModels.MoveResult.from(completed));
            }));
    }

    private Mono<Card> detach(Card source, String itemId, ReceivedCardMove move, String event) {
        boolean detached = source.getReceivedLinks().stream().anyMatch(link -> itemId.equals(link.receivedItemId())
            && link.unlink() != null && move.requestId().equals(link.unlink().requestId()));
        if (detached) { return writes.acknowledge(source, event); }
        requireSource(source, itemId);
        var unlink = new Card.ReceivedUnlink(move.requestId(), move.sourceCardVersion(), move.reason(), move.actor(),
            move.startedAt());
        return writes.detach(source, itemId, unlink, "MOVE_RECEIVED_FROM", event,
            List.of(new AuditEvent.Change("targetCardId", null, move.targetCardId())));
    }

    private Mono<Card> attach(ReceivedItem item, Card target, ReceivedCardMove move, String event) {
        var link = new Card.ReceivedLink(move.requestId(), item.getMetadata().getName(),
            ReceivedItem.number(item.getSpec().sequence()), move.targetCardVersion(), move.receivedVersion(),
            move.reason(), move.actor(), move.startedAt(), null);
        return writes.attach(target, link, "MOVE_RECEIVED_TO", event,
            ReceivedCardLinks.differences(item.getSpec().fields(), target),
            List.of(new AuditEvent.Change("sourceCardId", move.sourceCardId(), null)));
    }

    private static void requireSource(Card source, String itemId) {
        if (source.getPendingAudit() != null) { throw conflict("原卡片尚有审计待补记，请先补记"); }
        if (!source.currentReceivedIds().contains(itemId)) { throw conflict("原卡片与来物没有当前关联"); }
    }

    private static void requireUnusedOnCard(Card card, String requestId) {
        if (card.getReceivedLinks().stream().anyMatch(link -> requestId.equals(link.requestId())
            || (link.unlink() != null && requestId.equals(link.unlink().requestId())))) {
            throw conflict("此请求编号已用于其他关联操作");
        }
    }
}
