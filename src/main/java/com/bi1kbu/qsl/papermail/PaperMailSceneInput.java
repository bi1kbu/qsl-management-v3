package com.bi1kbu.qsl.papermail;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class PaperMailSceneInput extends ValueDeserializer<PaperMailEvent.Scene> {
    @Override public PaperMailEvent.Scene deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            try { return PaperMailEvent.Scene.valueOf(parser.getString()); }
            catch (IllegalArgumentException ignored) { /* Boundary error below retains the supported names. */ }
        }
        return context.reportInputMismatch(PaperMailEvent.Scene.class, "邮件场景须为 PRODUCED、DISPATCHED 或 RECEIVED 字符串");
    }
}
