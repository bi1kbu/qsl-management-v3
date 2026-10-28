package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.audit.AuditEvent;
import com.bi1kbu.qsl.audit.AuditWriter;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** Specific card return action. The caller owns the CardOperations queue for its whole use case. */
public final class CardReturns {
    private final ReactiveExtensionClient client;
    private final CardOperations operations;
    private final AuditWriter audit;

    public CardReturns(ReactiveExtensionClient client, CardOperations operations, AuditWriter audit) {
        this.client = client;
        this.operations = operations;
        this.audit = audit;
    }

    public Mono<Card> apply(String callsignId, String cardId, Card.ReturnRecord command) {
        return client.fetch(Card.class, cardId)
            .filter(card -> callsignId.equals(card.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "本实例中不存在此卡片")))
            .flatMap(card -> {
                var existing = card.getReturnHistory().stream()
                    .filter(item -> item.requestId().equals(command.requestId())).findFirst();
                if (existing.isPresent()) {
                    var old = existing.get();
                    if (!old.equals(command)) { return Mono.error(conflict("退回请求编号已用于其他内容")); }
                    return acknowledge(card, cardId + ":return:" + command.requestId());
                }
                validate(card, command.target(), command.version());
                var previous = card.getSpec().stage();
                var history = new ArrayList<>(card.getReturnHistory());
                history.add(command);
                card.setReturnHistory(history);
                card.setSpec(card.getSpec().returnedTo(command.target(), command.actor(), command.at()));
                var changes = new ArrayList<>(List.of(
                    new AuditEvent.Change("stage", previous.name(), command.target().name()),
                    new AuditEvent.Change("return.parcelId", null, command.parcelId())));
                var production = command.production();
                if (production != null) {
                    changes.add(new AuditEvent.Change("return.previousProduction.method", null, production.method().name()));
                    changes.add(new AuditEvent.Change("return.previousProduction.actor", null, production.actor()));
                    changes.add(new AuditEvent.Change("return.previousProduction.at", null, production.at().toString()));
                }
                card.setPendingAudit(new AuditEvent(cardId + ":return:" + command.requestId(), command.at(),
                    command.actor(), callsignId, "Card", cardId,
                    command.target() == Card.Stage.REWORK ? "RETURN_TO_PRODUCTION" : "RETURN_TO_CREATION", changes));
                return operations.write(client.update(card))
                    .flatMap(value -> acknowledge(value, cardId + ":return:" + command.requestId()));
            });
    }

    public static void validate(Card card, Card.Stage target, Long version) {
        var spec = card.getSpec();
        if (card.handoverLocksContent()) { throw conflict("已面交或面交未知的卡片不能退回"); }
        if (spec.released() || card.getPendingAudit() != null) {
            throw conflict("已释放或尚有审计待补记的卡片不能退回");
        }
        if (!version.equals(card.getMetadata().getVersion())) { throw conflict("卡片已被修改，请重新读取"); }
        if ((target == Card.Stage.REWORK && spec.stage() != Card.Stage.MADE)
            || (target == Card.Stage.CREATION && spec.stage() != Card.Stage.REWORK)) {
            throw conflict("卡片当前阶段不允许此退回操作");
        }
    }

    private Mono<Card> acknowledge(Card card, String eventId) {
        if (card.getPendingAudit() == null) { return Mono.just(card); }
        if (!eventId.equals(card.getPendingAudit().id())) {
            return Mono.error(conflict("卡片有其他操作审计待补记"));
        }
        return audit.append(card.getPendingAudit()).then(Mono.defer(() -> {
            card.setPendingAudit(null);
            return operations.write(client.update(card));
        })).onErrorMap(error -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "卡片退回已保存，审计追加或确认失败；请继续原退回任务", error));
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
