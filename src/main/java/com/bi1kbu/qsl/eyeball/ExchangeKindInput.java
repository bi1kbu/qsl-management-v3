package com.bi1kbu.qsl.eyeball;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Registration kind must be named explicitly, never inferred from an enum ordinal. */
public class ExchangeKindInput extends ValueDeserializer<EyeballExchange.Kind> {
    @Override
    public EyeballExchange.Kind deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            return switch (parser.getString()) {
                case "ONLINE" -> EyeballExchange.Kind.ONLINE;
                case "OFFLINE" -> EyeballExchange.Kind.OFFLINE;
                default -> invalid(context);
            };
        }
        return invalid(context);
    }

    private static EyeballExchange.Kind invalid(DeserializationContext context) {
        return context.reportInputMismatch(EyeballExchange.Kind.class,
            "交换类型必须使用 ONLINE 或 OFFLINE 字符串");
    }
}
