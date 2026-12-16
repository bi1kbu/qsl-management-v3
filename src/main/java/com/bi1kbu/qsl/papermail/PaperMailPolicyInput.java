package com.bi1kbu.qsl.papermail;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class PaperMailPolicyInput extends ValueDeserializer<PaperMailSettings.Policy> {
    @Override public PaperMailSettings.Policy deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            try { return PaperMailSettings.Policy.valueOf(parser.getString()); }
            catch (IllegalArgumentException ignored) { /* Boundary error below retains the supported names. */ }
        }
        return context.reportInputMismatch(PaperMailSettings.Policy.class, "邮件策略须为 AUTO_SEND、MANUAL 或 AUTO_SKIP 字符串");
    }
}
