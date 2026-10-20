package com.bi1kbu.qsl.card;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** A production confirmation must name its method explicitly, never an enum ordinal. */
public class ProductionMethodInput extends ValueDeserializer<Card.ProductionMethod> {
    @Override
    public Card.ProductionMethod deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            return switch (parser.getString()) {
                case "HANDWRITTEN" -> Card.ProductionMethod.HANDWRITTEN;
                case "EXTERNAL_PRINT" -> Card.ProductionMethod.EXTERNAL_PRINT;
                default -> invalid(context);
            };
        }
        return invalid(context);
    }

    private static Card.ProductionMethod invalid(DeserializationContext context) {
        return context.reportInputMismatch(Card.ProductionMethod.class,
            "制作方式必须使用 HANDWRITTEN 或 EXTERNAL_PRINT 字符串");
    }
}
