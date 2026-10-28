package com.bi1kbu.qsl.card;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Delivery facts must use explicit names, never enum ordinals. */
public class HandoverStatusInput extends ValueDeserializer<Card.HandoverStatus> {
    @Override
    public Card.HandoverStatus deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            return switch (parser.getString()) {
                case "NOT_HANDED_OVER" -> Card.HandoverStatus.NOT_HANDED_OVER;
                case "HANDED_OVER" -> Card.HandoverStatus.HANDED_OVER;
                case "UNKNOWN" -> Card.HandoverStatus.UNKNOWN;
                default -> invalid(context);
            };
        }
        return invalid(context);
    }

    private static Card.HandoverStatus invalid(DeserializationContext context) {
        return context.reportInputMismatch(Card.HandoverStatus.class,
            "面交状态必须使用 NOT_HANDED_OVER、HANDED_OVER 或 UNKNOWN 字符串");
    }
}
