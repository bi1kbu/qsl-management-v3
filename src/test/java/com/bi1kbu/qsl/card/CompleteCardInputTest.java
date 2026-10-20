package com.bi1kbu.qsl.card;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.ResolvableType;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.JacksonJsonDecoder;

class CompleteCardInputTest {
    // Use the Halo HTTP decoder: its enum defaults accept numeric ordinals without this boundary.
    private static final JacksonJsonDecoder DECODER = new JacksonJsonDecoder();

    @ParameterizedTest
    @EnumSource(Card.ProductionMethod.class)
    void acceptsOnlyTheExplicitProductionMethodName(Card.ProductionMethod method) {
        assertThat(decode("{\"version\":1,\"method\":\"" + method.name() + "\"}").method())
            .isEqualTo(method);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "-1", "0.0", "true", "false", "[]", "{}",
        "\"0\"", "\"\"", "\" \"", "\"HANDWRITTEN \"", "\"handwritten\"", "\"UNKNOWN\""})
    void rejectsOrdinalCoercionAndUnrecognizedMethods(String token) {
        assertThatThrownBy(() -> decode("{\"version\":1,\"method\":" + token + "}"))
            .isInstanceOf(DecodingException.class);
    }

    @Test
    void missingAndNullMethodRemainForRequiredBusinessValidation() {
        assertThat(decode("{\"version\":1}").method()).isNull();
        assertThat(decode("{\"version\":1,\"method\":null}").method()).isNull();
    }

    private static CardModels.CompleteCard decode(String json) {
        var buffer = DefaultDataBufferFactory.sharedInstance.wrap(json.getBytes(StandardCharsets.UTF_8));
        return (CardModels.CompleteCard) DECODER.decode(buffer,
            ResolvableType.forClass(CardModels.CompleteCard.class), MediaType.APPLICATION_JSON, Map.of());
    }
}
