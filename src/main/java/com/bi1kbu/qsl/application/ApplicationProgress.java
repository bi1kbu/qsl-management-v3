package com.bi1kbu.qsl.application;

import com.bi1kbu.qsl.card.Card;
import com.bi1kbu.qsl.card.CardDelivery;
import com.bi1kbu.qsl.card.CardQuery;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Public progress has explicit fields; staff identities, object IDs and contact details never pass through. */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApplicationProgress(String stationCallsign, String call, CardApplication.Kind kind,
                                  Instant submittedAt, List<Choice> choices, CardApplication.State state,
                                  Instant reviewedAt, boolean processing, Instant correctionDeadline,
                                  String rejectionReason, String correctionInstructions, List<Item> cards) {
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Choice(String name, String designVersion, int qsoCount, int eyeballCardCount) { }
    public enum ItemState { RESERVED, CREATED, ENDED, CANCELLED }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(int number, String designName, String designVersion, int qsoCount, ItemState state,
                       String endReason, Card.Stage stage, CardQuery.Delivery delivery, boolean released) { }

    static ApplicationProgress from(CardApplication application, Map<Integer, Card> actual,
                                    Map<String, CardQuery.Delivery> deliveries) {
        var spec = application.getSpec();
        var selected = new LinkedHashMap<String, Choice>();
        for (var item : spec.selections()) {
            var previous = selected.get(item.designId());
            int count = previous == null ? 1 : previous.qsoCount() + 1;
            selected.put(item.designId(), new Choice(item.designName(), item.designVersion(),
                spec.kind() == CardApplication.Kind.QSL ? count : 0,
                spec.kind() == CardApplication.Kind.EYEBALL ? 1 : 0));
        }
        var planned = application.getAllocations().stream().map(plan -> {
            var choice = selected.get(plan.cardDesignId());
            var card = actual.get(plan.number());
            var ended = application.getItemResults().stream().filter(result -> result.number() == plan.number()
                && result.state() == ApplicationFulfilment.ItemState.ENDED).findFirst().orElse(null);
            return new Item(plan.number(), choice.name(), choice.designVersion(), plan.qsos().size(),
                card != null ? ItemState.CREATED : ended != null ? ItemState.ENDED
                    : application.getState() == CardApplication.State.REJECTED ? ItemState.CANCELLED : ItemState.RESERVED,
                ended == null ? null : ended.reason(), card == null ? null : card.getSpec().stage(),
                card == null ? null : CardDelivery.current(card, deliveries.get(card.getMetadata().getName())),
                card != null && card.getSpec().released());
        }).toList();
        boolean correcting = application.getState() == CardApplication.State.WAITING_CORRECTION
            && application.lastCorrection() != null;
        return new ApplicationProgress(spec.stationCallsign(), spec.call(), spec.kind(), spec.submittedAt(),
            List.copyOf(selected.values()), application.getState(),
            application.currentDecision() == null ? null : application.currentDecision().at(),
            application.getPreparationPending() || application.getPendingAudit() != null || application.getPendingEnd() != null,
            correcting ? application.lastCorrection().deadline() : null,
            application.getState() == CardApplication.State.REJECTED && application.currentDecision() != null
                ? application.currentDecision().reason() : null,
            correcting ? application.lastCorrection().instructions() : null, planned);
    }
}
