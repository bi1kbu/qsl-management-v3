package com.bi1kbu.qsl.received;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class ReceivedKindInput extends ValueDeserializer<ReceivedItem.Kind> {
    @Override
    public ReceivedItem.Kind deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            return switch (parser.getString()) {
                case "QSL" -> ReceivedItem.Kind.QSL;
                case "EYEBALL" -> ReceivedItem.Kind.EYEBALL;
                case "OTHER" -> ReceivedItem.Kind.OTHER;
                default -> invalid(context);
            };
        }
        return invalid(context);
    }

    private static ReceivedItem.Kind invalid(DeserializationContext context) {
        return context.reportInputMismatch(ReceivedItem.Kind.class,
            "收到实物类型必须使用 QSL、EYEBALL 或 OTHER 字符串");
    }
}
