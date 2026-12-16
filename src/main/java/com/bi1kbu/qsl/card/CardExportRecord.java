package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.eqsl.card.EqslCard;
import java.util.List;

/** Export-only snapshots captured with the same business gates as the list projection. */
sealed interface CardExportRecord {
    Object summary();

    record Paper(CardModels.CardListItem summary, List<String> snapshotQsoIds, List<String> currentQsoIds,
                 String snapshotExchangeId, String currentExchangeId,
                 List<CardModels.CardActivity> activities) implements CardExportRecord {
        static Paper from(Card card, CardQuery.Delivery delivery) {
            var summary = CardModels.CardListItem.from(card, delivery);
            var activity = card.getEyeball() == null ? null : card.getEyeball().activity();
            return new Paper(summary, card.getSpec().qsoSnapshots().stream()
                .map(Card.QsoSnapshot::qsoId).toList(), card.currentQsoIds().stream().sorted().toList(),
                card.getEyeball() == null ? null : card.getEyeball().exchangeId(), card.currentExchangeId(),
                activity == null ? summary.identity().activities() : List.of(new CardModels.CardActivity(activity.id(), activity.name())));
        }
    }

    record Electronic(CardRecordsQuery.ElectronicRecord summary, String snapshotQsoId, String currentQsoId,
                      EqslCard.Png image) implements CardExportRecord { }
}
