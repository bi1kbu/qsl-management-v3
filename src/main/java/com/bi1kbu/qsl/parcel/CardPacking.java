package com.bi1kbu.qsl.parcel;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.qso.CallsignSubject;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ReactiveExtensionClient;

/** A read-only card boundary. Parcel writes never change card content or production. */
@Component
public class CardPacking {
    private final ReactiveExtensionClient client;

    public CardPacking(ReactiveExtensionClient client) { this.client = client; }

    public Mono<Void> requirePackable(String callsignId, String cardId, Long version,
                                      String recipientCallsign) {
        return packableCard(callsignId, cardId, version).doOnNext(card -> {
            if (card.getEyeball() != null) {
                requireRecipient(card.getEyeball().fields().call(), recipientCallsign);
            } else {
                card.getSpec().qsoSnapshots().forEach(snapshot ->
                    requireRecipient(snapshot.fields().call(), recipientCallsign));
            }
        }).then();
    }

    private static void requireRecipient(String fullCall, String recipientCallsign) {
        String suggestion = CallsignSubject.suggestion(fullCall);
        if (suggestion != null && !suggestion.equals(recipientCallsign)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "最终接收主呼号须与卡片可确定的对方主体一致：" + suggestion);
        }
    }

    private Mono<Card> packableCard(String callsignId, String cardId, Long version) {
        if (version == null || version < 0) {
            return Mono.error(InputText.invalid("须提供当前卡片版本"));
        }
        return requireCard(callsignId, cardId).flatMap(card -> {
            var spec = card.getSpec();
            if (card.type() == Card.Type.EYEBALL_OFFLINE) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "线下眼球卡只记录面交，不能创建寄送包裹"));
            }
            if (spec.stage() != Card.Stage.MADE || card.getProduction() == null
                || card.voided() || spec.released() || spec.deleted() || card.getPendingAudit() != null) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "卡片须已完成制卡、未释放、未软删除且无待补审计才能入包"));
            }
            if (!version.equals(card.getMetadata().getVersion())) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "卡片已被修改，请重新读取后打包"));
            }
            CardDelivery.requireInHand(card);
            return Mono.just(card);
        });
    }

    public Mono<Card> requireOwned(String callsignId, String cardId) {
        return requireCard(callsignId, cardId);
    }

    public Mono<ParcelModels.PublicCard> publicCard(String callsignId, String cardId) {
        // Soft deletion preserves historical parcel membership and confirmation identity.
        return requireCard(callsignId, cardId).map(card -> new ParcelModels.PublicCard(cardId,
            card.getSpec().qsoSnapshots().stream().map(snapshot -> {
                var fields = snapshot.fields();
                return new ParcelModels.PublicQso(fields.qsoDate() == null ? null
                    : fields.qsoDate().toString(), fields.mode(), fields.band());
            }).toList(), card.type(),
            card.getEyeball() == null ? null : card.getEyeball().fields().exchangeDate(),
            card.getEyeball() == null ? null : card.getEyeball().fields().exchangeTime()));
    }

    private Mono<Card> requireCard(String callsignId, String cardId) {
        return client.fetch(Card.class, cardId)
            .filter(card -> callsignId.equals(card.getSpec().callsignId()))
            .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                "本实例中不存在此卡片")));
    }
}
