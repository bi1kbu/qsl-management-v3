package com.bi1kbu.qsl.application;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

public class ApplicationReviewModeInput extends ValueDeserializer<ApplicationSettings.ReviewMode> {
    @Override
    public ApplicationSettings.ReviewMode deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.hasToken(JsonToken.VALUE_STRING)) {
            if ("MANUAL".equals(parser.getString())) { return ApplicationSettings.ReviewMode.MANUAL; }
            if ("AUTO_APPROVE".equals(parser.getString())) { return ApplicationSettings.ReviewMode.AUTO_APPROVE; }
        }
        return context.reportInputMismatch(ApplicationSettings.ReviewMode.class,
            "审核方式必须使用 MANUAL 或 AUTO_APPROVE 字符串");
    }
}
