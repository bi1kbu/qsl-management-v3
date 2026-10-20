package com.bi1kbu.qsl.api;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Keeps integer API inputs exact instead of Jackson's default fractional/string coercion. */
public class IntegerInput extends ValueDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
            return context.reportInputMismatch(Long.class,
                "数量或版本必须使用 JSON 整数，不能使用小数或字符串");
        }
        return parser.getLongValue();
    }
}
