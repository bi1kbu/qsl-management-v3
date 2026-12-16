package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class CardDeliveryTest {
    private static final Instant AT = Instant.parse("2026-12-07T01:02:03Z");

    @Test
    void preissuedBlankCannotBePackedEvenAfterProductionButRemainsInHandForCancellation() {
        var card = madeBlank();
        card.setPreissue(new Card.Preissue("request", "digest", 1, 1, null));

        assertThat(CardDelivery.canPack(card)).isFalse();
        assertThat(CardDelivery.current(card, null)).isEqualTo(CardQuery.Delivery.UNPACKED);
        assertThatCode(() -> CardDelivery.requireInHand(card)).doesNotThrowAnyException();
    }

    @Test
    void historicalMissingFieldsDoNotBecomePreissuedAndKeepVerifiedCustodyRules() {
        var card = madeBlank();
        card.setHandover(new Card.Handover(Card.HandoverStatus.UNKNOWN, null, null, null, null));
        assertThat(CardDelivery.canPack(card)).isFalse();

        card.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, "operator", AT));
        assertThat(CardDelivery.canPack(card)).isTrue();
    }

    private static Card madeBlank() {
        var card = new Card();
        card.setSpec(new Card.Spec("scope", "design", "卡款", List.of(), Card.Stage.MADE,
            false, false, null, null, "operator", AT, "operator", AT));
        card.setEyeball(new Card.EyeballSnapshot(null,
            new EyeballFields(null, null, null, null, null, null), EyeballExchange.Kind.OFFLINE, null));
        card.setProduction(new Card.Production(Card.ProductionMethod.EXTERNAL_PRINT, "operator", AT));
        card.setHandover(new Card.Handover(Card.HandoverStatus.NOT_HANDED_OVER, null, null, "operator", AT));
        return card;
    }
}
