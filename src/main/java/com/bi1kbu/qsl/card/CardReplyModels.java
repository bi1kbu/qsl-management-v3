package com.bi1kbu.qsl.card;

import com.bi1kbu.qsl.api.IntegerInput;
import com.bi1kbu.qsl.eyeball.EyeballExchange;
import com.bi1kbu.qsl.eyeball.EyeballFields;
import tools.jackson.databind.annotation.JsonDeserialize;

public final class CardReplyModels {
    private CardReplyModels() { }

    public record ReplyQsl(CardModels.CreateCard card,
                           @JsonDeserialize(using = IntegerInput.class) Long receivedVersion,
                           String reason) { }

    public record ReplyEyeball(String requestId, String batchId,
                               @JsonDeserialize(using = IntegerInput.class) Long designVersion,
                               @JsonDeserialize(using = IntegerInput.class) Long batchVersion,
                               @JsonDeserialize(using = IntegerInput.class) Long receivedVersion,
                               EyeballExchange.Kind kind, EyeballFields fields,
                               String occasion, String reason) { }
}
