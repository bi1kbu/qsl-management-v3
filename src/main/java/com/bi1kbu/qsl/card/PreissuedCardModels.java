package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class PreissuedCardModels {
    private PreissuedCardModels() { }

    public record Create(String requestId, String cardDesignId,
                          @JsonDeserialize(using = IntegerInput.class) Long designVersion,
                          @JsonDeserialize(using = IntegerInput.class) Long quantity) { }

    public record Issue(String requestId, @JsonDeserialize(using = IntegerInput.class) Long version,
                         String call, String activityId, String date, String time,
                         String location, String myCity, String myCityIntl, String message,
                         @JsonDeserialize(using = ProductionMethodInput.class) Card.ProductionMethod method) { }

    public record Cards(List<CardModels.CardView> items, int page, int size, long total) { }
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record InspectedCard(String cardId, int index, boolean exists, Card.Stage stage,
                                 boolean released, boolean deleted, boolean issued, boolean auditPending) { }
    public record Inspection(List<InspectedCard> items, int quantity, boolean complete) { }
    public record Failure(String cardId, int index, int status, String message) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Batch(List<CardModels.CardView> items, int quantity, boolean complete, Failure failure) {
        public Batch { items = List.copyOf(items); }
    }
}
