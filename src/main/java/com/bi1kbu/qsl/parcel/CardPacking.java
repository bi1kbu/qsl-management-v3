package com.bi1kbu.qsl.parcel;

import static run.halo.app.extension.index.query.Queries.in;

import com.bi1kbu.qsl.api.InputText;
import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.qso.CallsignSubject;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.ReactiveExtensionClient;

/** A read-only card boundary. Parcel writes never change card content or production. */
@Component
public class CardPacking {
    private final ReactiveExtensionClient client;

    public CardPacking(ReactiveExtensionClient client) { this.client = client; }

    public Mono<Void> requirePackable(String callsignId, String cardId, Long version,
                                      String recipientCallsign) {
        return packableCard(callsignId, cardId, version)
            .doOnNext(card -> requireRecipient(card, recipientCallsign)).then();
    }

    static void requireRecipient(Card card, String recipientCallsign) {
        knownRecipients(card).filter(subject -> !subject.equals(recipientCallsign)).findFirst()
            .ifPresent(subject -> {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "最终接收主呼号须与卡片可确定的对方主体一致：" + subject);
            });
    }

    static String recipientCallsign(Card card) {
        var subjects = knownRecipients(card).distinct().limit(2).toList();
        return subjects.size() == 1 ? subjects.getFirst() : null;
    }

    private static Stream<String> knownRecipients(Card card) {
        var eye = card.getEyeball();
        return (eye != null ? Stream.of(eye.fields().counterpartSubject())
            : card.getSpec().qsoSnapshots().stream().map(snapshot -> CallsignSubject.recorded(snapshot.fields())))
            .filter(Objects::nonNull);
    }

    Mono<Card> packableCard(String callsignId, String cardId, Long version) {
        if (version == null || version < 0) {
            return Mono.error(InputText.invalid("须提供当前卡片版本"));
        }
        return requireCard(callsignId, cardId).flatMap(card -> {
            if (!CardDelivery.canPack(card)) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "卡片须已完成制卡、可交付、未释放、未删除且无待补审计才能入包"));
            }
            if (!version.equals(card.getMetadata().getVersion())) {
                return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                    "卡片已被修改，请重新读取后打包"));
            }
            return Mono.just(card);
        });
    }

    public Mono<Card> requireOwned(String callsignId, String cardId) {
        return requireCard(callsignId, cardId);
    }

    Mono<Map<String, String>> eyeballOwners(Set<String> cardIds) {
        return Flux.fromIterable(cardIds).buffer(1000).concatMap(ids ->
            client.listAll(Card.class, ListOptions.builder().andQuery(in("metadata.name", Set.copyOf(ids)))
                .andQuery(in("type", List.of(Card.Type.EYEBALL_ONLINE.name(), Card.Type.EYEBALL_OFFLINE.name())))
                .build(), Sort.unsorted()))
            .filter(card -> cardIds.contains(card.getMetadata().getName()) && card.getEyeball() != null)
            .collectMap(card -> card.getMetadata().getName(), card -> card.getSpec().callsignId());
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
