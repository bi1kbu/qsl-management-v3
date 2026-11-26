package com.bi1kbu.qsl.eqsl.template;

import com.bi1kbu.qsl.eqsl.render.EqslPngRenderer.VerticalAlignment;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** Rejects enum indexes and blank strings instead of confusing them with legacy absence. */
public final class EqslVerticalAlignmentInput extends ValueDeserializer<VerticalAlignment> {
    @Override
    public VerticalAlignment deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.hasToken(JsonToken.VALUE_STRING)) {
            return context.reportInputMismatch(VerticalAlignment.class,
                "垂直对齐必须使用 TOP、MIDDLE 或 BOTTOM 字符串");
        }
        return switch (parser.getString()) {
            case "TOP" -> VerticalAlignment.TOP;
            case "MIDDLE" -> VerticalAlignment.MIDDLE;
            case "BOTTOM" -> VerticalAlignment.BOTTOM;
            default -> context.reportInputMismatch(VerticalAlignment.class,
                "垂直对齐必须使用 TOP、MIDDLE 或 BOTTOM 字符串");
        };
    }
}
