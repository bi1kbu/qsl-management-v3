package com.bi1kbu.qsl.eyeball;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Historical giving facts require explicit names so unknown can never become given. */
public class GivingInput extends ValueDeserializer<EyeballExchange.Giving> {
    @Override
    public EyeballExchange.Giving deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            return switch (parser.getString()) {
                case "GIVEN" -> EyeballExchange.Giving.GIVEN;
                case "NOT_GIVEN" -> EyeballExchange.Giving.NOT_GIVEN;
                case "UNKNOWN" -> EyeballExchange.Giving.UNKNOWN;
                default -> invalid(context);
            };
        }
        return invalid(context);
    }

    private static EyeballExchange.Giving invalid(DeserializationContext context) {
        return context.reportInputMismatch(EyeballExchange.Giving.class,
            "给卡事实必须使用 GIVEN、NOT_GIVEN 或 UNKNOWN 字符串");
    }
}
