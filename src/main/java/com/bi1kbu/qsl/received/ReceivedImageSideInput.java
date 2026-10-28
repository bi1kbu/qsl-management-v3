package com.bi1kbu.qsl.received;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class ReceivedImageSideInput extends ValueDeserializer<ReceivedImage.Side> {
    @Override
    public ReceivedImage.Side deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            return switch (parser.getString()) {
                case "FRONT" -> ReceivedImage.Side.FRONT;
                case "BACK" -> ReceivedImage.Side.BACK;
                case "OTHER" -> ReceivedImage.Side.OTHER;
                default -> invalid(context);
            };
        }
        return invalid(context);
    }

    private static ReceivedImage.Side invalid(DeserializationContext context) {
        return context.reportInputMismatch(ReceivedImage.Side.class,
            "图片用途必须使用 FRONT、BACK 或 OTHER 字符串");
    }
}
